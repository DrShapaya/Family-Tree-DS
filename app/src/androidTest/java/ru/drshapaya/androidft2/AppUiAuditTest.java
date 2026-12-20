package ru.drshapaya.androidft2;

import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.SystemClock;
import android.test.InstrumentationTestCase;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Diagnostic captures and regression reproducers. Uses synthetic records and restores the tree. */
public final class AppUiAuditTest extends InstrumentationTestCase {
    MainActivity a; TreeState original; String language; boolean hadTraining,training;
    JSONArray observations=new JSONArray();
    void main(Runnable run){
        Throwable[] error={null};
        getInstrumentation().runOnMainSync(()->{try{run.run();}catch(Throwable failure){error[0]=failure;}});
        if(error[0]!=null)throw new AssertionError(error[0]);
    }
    Object field(Object o,String n){try{Field f=o.getClass().getDeclaredField(n);f.setAccessible(true);return f.get(o);}catch(Exception e){throw new AssertionError(e);}}
    Object call(Object o,String n,Class<?>[] types,Object...args){try{Method m=o.getClass().getDeclaredMethod(n,types);m.setAccessible(true);return m.invoke(o,args);}catch(Exception e){throw new AssertionError(e);}}
    void idle(){getInstrumentation().waitForIdleSync();SystemClock.sleep(650);}
    View top(){
        List<View> roots=TestWindowRoots.views();
        for(View root:roots)if(root.isShown()&&root.hasWindowFocus())return root;
        throw new AssertionError("No focused application window");
    }
    View awaitTag(String tag){
        long deadline=SystemClock.uptimeMillis()+5_000;
        View[] found={null};
        do{
            main(()->{for(View root:TestWindowRoots.views()){
                if(root.isShown()&&root.hasWindowFocus())found[0]=root.findViewWithTag(tag);
            }});
            if(found[0]!=null)return found[0];
            SystemClock.sleep(25);
        }while(SystemClock.uptimeMillis()<deadline);
        throw new AssertionError("Missing view in focused window: "+tag);
    }
    void clickTag(String tag){View view=awaitTag(tag);main(()->assertTrue("Not clickable: "+tag,view.performClick()));idle();}
    View text(View v,String value){if(v instanceof TextView && value.contentEquals(((TextView)v).getText()))return v;if(v instanceof ViewGroup)for(int i=0;i<((ViewGroup)v).getChildCount();i++){View r=text(((ViewGroup)v).getChildAt(i),value);if(r!=null)return r;}return null;}
    void click(String s){main(()->{View v=text(top(),s);assertNotNull(s,v);v.performClick();});idle();}
    void back(){TestWindowRoots.pressBack(getInstrumentation());idle();}
    @Override protected void setUp() throws Exception {
        super.setUp(); Context c=getInstrumentation().getTargetContext();language=AppLanguage.mode(c);AppLanguage.setMode(c,"ru");
        android.content.SharedPreferences p=c.getSharedPreferences("androidft-ui",0);hadTraining=p.contains("training_offer_handled");training=p.getBoolean("training_offer_handled",false);p.edit().putBoolean("training_offer_handled",true).commit();
        a=(MainActivity)getInstrumentation().startActivitySync(new Intent(c,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK));
        TestStartup.await(getInstrumentation(),a);idle();
        main(()->{original=TreeStateCopier.copy(a.state);a.state=sample();a.applyStateSettings();call(a,"buildUi",new Class<?>[]{});a.bindState();a.showPanel("");a.treeView.fit();});idle();
    }
    TreeState sample(){TreeState s=new TreeState();Person p=s.addPerson("Соколова Александра Константиновна",4000,3000);p.bornYear="1987";p.place="Томск";return s;}
    @Override protected void tearDown() throws Exception {
        if(a!=null){main(()->{Object editor=field(a,"editorModule");Dialog d=(Dialog)field(editor,"currentPersonDialog");if(d!=null)d.dismiss();});
            for(int i=0;i<3 && TestWindowRoots.views().size()>1;i++)back();
            CountDownLatch saved=new CountDownLatch(1);main(()->{a.onlineReadOnly=false;a.state=original;a.applyStateSettings();((TreeSaveCoordinator)field(a,"saveCoordinator")).saveThen(ok->saved.countDown());});saved.await(15,TimeUnit.SECONDS);main(a::finish);}
        Context c=getInstrumentation().getTargetContext();AppLanguage.setMode(c,language);android.content.SharedPreferences.Editor restore=c.getSharedPreferences("androidft-ui",0).edit();if(hadTraining)restore.putBoolean("training_offer_handled",training);else restore.remove("training_offer_handled");restore.commit();super.tearDown();
    }
    File dir(){File d=new File(a.getExternalFilesDir(null),"app-audit");d.mkdirs();return d;}
    void capture(String name)throws Exception{idle();main(()->scan(top(),name));Bitmap b=getInstrumentation().getUiAutomation().takeScreenshot();try(FileOutputStream out=new FileOutputStream(new File(dir(),name+".png"))){b.compress(Bitmap.CompressFormat.PNG,100,out);}b.recycle();}
    void scan(View v,String screen){
        if(!v.isShown()||v.getWidth()==0||v.getHeight()==0)return;
        if(v instanceof TextView && !(v instanceof EditText)){
            TextView t=(TextView)v;android.text.Layout l=t.getLayout();String value=t.getText().toString();
            Rect rect=new Rect();boolean visible=t.getGlobalVisibleRect(rect);
            if(l!=null && !value.isEmpty() && visible && rect.height()>=t.getHeight()-2){
                boolean cutWidth=false,cutHeight=false;
                for(int i=0;i<l.getLineCount();i++){if(l.getEllipsisCount(i)>0||l.getLineWidth(i)>t.getWidth()-t.getCompoundPaddingLeft()-t.getCompoundPaddingRight()+2)cutWidth=true;}
                cutHeight=l.getLineBottom(l.getLineCount()-1)>t.getHeight()-t.getCompoundPaddingTop()-t.getCompoundPaddingBottom()+2;
                if(cutWidth||cutHeight)try{observations.put(new JSONObject().put("screen",screen).put("text",value).put("width",t.getWidth()).put("height",t.getHeight()).put("cutWidth",cutWidth).put("cutHeight",cutHeight));}catch(Exception e){throw new AssertionError(e);}
            }
        }
        if(v instanceof ViewGroup)for(int i=0;i<((ViewGroup)v).getChildCount();i++)scan(((ViewGroup)v).getChildAt(i),screen);
    }
    public void testGeometrySweep()throws Exception{
        for(String lang:new String[]{"ru","en"}){
            AppLanguage.setMode(a,lang);main(()->{call(a,"buildUi",new Class<?>[]{});a.bindState();a.showPanel("");});
            capture(lang+"-tree");
            for(String panel:new String[]{"view","card","links","more","files","branch","guides","people","settings"}){main(()->a.showPanel(panel));capture(lang+"-"+panel);}
            main(()->{a.showPanel("");a.openPersonEditor();});capture(lang+"-profile");
            click(AppLanguage.text(a,"Память · 0"));capture(lang+"-memory");
            click(AppLanguage.text(a,"Связи"));capture(lang+"-relations");back();
            main(()->call(a,"showAbout",new Class<?>[]{}));capture(lang+"-about");back();
            main(()->call(field(a,"filesModule"),"showPngSaveSettings",new Class<?>[]{}));capture(lang+"-png");back();
            main(()->call(field(a,"filesModule"),"showPdfSettings",new Class<?>[]{}));capture(lang+"-pdf");back();
            main(()->call(field(a,"quickStartModule"),"openDialog",new Class<?>[]{}));capture(lang+"-wizard");back();
        }
        try(FileOutputStream out=new FileOutputStream(new File(dir(),"geometry.json"))){out.write(observations.toString(2).getBytes("UTF-8"));}
    }
    public void testAddingChildrenKeepsCountWithHyphenatedCoParentId() {
        main(() -> {
            Person parent = a.state.selectedPerson();
            assertNotNull(parent);
            Person partner = new Person("synthetic-co-parent");
            partner.name = "Synthetic co-parent";
            partner.x = parent.x + 320;
            partner.y = parent.y;
            a.state.people.put(partner.id, partner);
            a.state.addRelation("partner", parent.id, partner.id, "left");

            a.addRelationAction("add-children-3|" + partner.id);

            assertEquals(5, a.state.people.size());
            assertEquals(3L, a.state.links.stream()
                .filter(link -> "parent".equals(link.type) && partner.id.equals(link.from)).count());
        });
    }

    public void testWizardMustRecheckEditingPermissionAtCommit()throws Exception{
        main(()->{a.state=new TreeState();a.bindState();a.quickStart();});idle();
        main(()->{EditText input=findEdit(top());assertNotNull(input);input.setText("Новая карточка");});click("Продолжить");
        main(()->a.onlineReadOnly=true);click("Создать дерево");capture("wizard-after-permission-revoked");
        assertTrue("Wizard replaced the tree after editing permission was revoked",a.state.people.isEmpty());
    }
    EditText findEdit(View v){if(v instanceof EditText)return (EditText)v;if(v instanceof ViewGroup)for(int i=0;i<((ViewGroup)v).getChildCount();i++){EditText found=findEdit(((ViewGroup)v).getChildAt(i));if(found!=null)return found;}return null;}
    public void testPngResetOnlyResetsSelectionAndControlsStayReachable()throws Exception{
        main(()->call(field(a,"filesModule"),"showPngSaveSettings",new Class<?>[]{}));idle();
        main(()->{
            ExportPreviewView preview=(ExportPreviewView)top().findViewWithTag("png.preview");
            assertTrue("Initial selection must be the whole tree",preview.export.isDefaultCrop());
            assertFalse(top().findViewWithTag("png.reset").isEnabled());
            ((android.widget.SeekBar)top().findViewWithTag("png.detailSlider")).setProgress(3);
            top().findViewWithTag("png.section.Размер текста").performClick();
            ((android.widget.SeekBar)top().findViewWithTag("png.fontSlider")).setProgress(3);
            top().findViewWithTag("png.section.Разделить на части").performClick();
            top().findViewWithTag("png.counter.Столбцы.plus").performClick();
        });idle();
        main(()->{
            ExportPreviewView preview=(ExportPreviewView)top().findViewWithTag("png.preview");
            preview.export.crop.inset(12,12);
            ((Runnable)field(preview,"changed")).run();
            assertTrue(top().findViewWithTag("png.reset").isEnabled());
            top().findViewWithTag("png.reset").performClick();
            assertTrue(preview.export.isDefaultCrop());
            assertEquals(1.06f,preview.export.fontScale,0.001f);
            assertEquals(1,preview.export.verticalCuts);
            assertEquals(3,((android.widget.SeekBar)top().findViewWithTag("png.detailSlider")).getProgress());
            assertFalse(top().findViewWithTag("png.reset").isEnabled());
            assertTrue(top().findViewWithTag("png.save").isShown());
        });
        capture("png-reset-and-controls");back();
    }
    public void testImportMustRecheckEditingPermissionAtCommit()throws Exception{
        TreeState before=a.state;TreeState incoming=new TreeState();incoming.addPerson("Импорт",4000,3000);
        main(()->call(field(a,"filesModule"),"confirmImportedTree",new Class<?>[]{TreeState.class,String.class,String.class},incoming,"audit.json",""));idle();
        main(()->{a.onlineReadOnly=true;top().findViewWithTag("appDialog.action.1").performClick();});idle();capture("import-after-permission-revoked");
        assertSame("Import replaced the tree after editing permission was revoked",before,a.state);
    }

    public void testPngAppearanceInAllThemes()throws Exception{
        for(String theme:new String[]{"light","dark","clean"}) for(String lang:new String[]{"ru","en"}){
            AppLanguage.setMode(a,lang);
            main(()->{
                a.theme=theme;a.state.theme=theme;
                AppThemePalette.setDark("dark".equals(theme));AppThemePalette.setClean("clean".equals(theme));
                call(a,"buildUi",new Class<?>[]{});a.bindState();a.showPanel("");
                call(field(a,"filesModule"),"showPngSaveSettings",new Class<?>[]{});
            });idle();
            main(()->{
                View preview=top().findViewWithTag("png.preview");Rect visible=new Rect();
                assertTrue("PNG preview must remain usable",preview.getGlobalVisibleRect(visible)&&visible.height()>=a.dp(64));
            });
            if("en".equals(lang))main(()->assertEnglishUi(top()));
            capture("png-"+theme+"-"+lang);
            main(()->{
                top().findViewWithTag("png.section.Оформление").performClick();
            });idle();
            main(()->((android.widget.ScrollView)top().findViewWithTag("png.controls")).fullScroll(View.FOCUS_DOWN));
            idle();capture("png-appearance-"+theme+"-"+lang);
            clickTag("png.style.Фон");
            clickTag("appDialog.choice.1");
            main(()->assertEquals(RewardCatalog.STANDARD,((ExportPreviewView)top().findViewWithTag("png.preview")).export.background));
            back();
        }
    }

    public void testLargeInAppFontUsesCompactLayout()throws Exception{
        main(()->{
            a.state.fontScale=1.1f;a.applyStateSettings();
            call(a,"buildUi",new Class<?>[]{});a.bindState();a.showPanel("card");
            assertTrue("The in-app font setting must also enable compact layout",UiSizing.stack(a));
        });capture("large-app-font-card");
        main(()->{a.showPanel("");a.openPersonEditor();});capture("large-app-font-profile");back();
        main(()->call(field(a,"filesModule"),"showPngSaveSettings",new Class<?>[]{}));
        capture("large-app-font-png");back();
    }

    public void testAboutCompactActionsAndSupportLabels()throws Exception{
        for(String theme:new String[]{"light","dark","clean"}) for(String lang:new String[]{"ru","en"}){
            AppLanguage.setMode(a,lang);
            main(()->{
                a.theme=theme;a.state.theme=theme;
                AppThemePalette.setDark("dark".equals(theme));AppThemePalette.setClean("clean".equals(theme));
                call(a,"buildUi",new Class<?>[]{});a.bindState();a.showPanel("");
                call(field(a,"aboutModule"),"open",new Class<?>[]{});
            });idle();
            main(()->{
                android.widget.ScrollView scroll=(android.widget.ScrollView)top().findViewWithTag("about.scroll");
                assertFalse("About must not show a browser-like scrollbar",scroll.isVerticalScrollBarEnabled());
                Rect social=new Rect(),actions=new Rect();
                assertTrue(top().findViewWithTag("about.socials").getGlobalVisibleRect(social));
                assertTrue(top().findViewWithTag("about.appActions").getGlobalVisibleRect(actions));
                assertTrue("Social links and app actions must be separated",social.right<actions.left);
                assertTrue("Both groups must share the same vertical alignment",Math.abs(social.centerY()-actions.centerY())<=1);
                for(String tag:new String[]{"telegram","chat","github","store","share","rate"}){
                    View button=top().findViewWithTag("about."+tag);Rect visible=new Rect();
                    assertTrue(tag+" must remain fully visible",button.getGlobalVisibleRect(visible)&&visible.width()>=button.getWidth()-1&&visible.height()>=button.getHeight()-1);
                    assertTrue(tag+" needs an accessible label",button.getContentDescription()!=null&&button.getContentDescription().length()>0);
                    assertTrue(tag+" needs a usable touch target",button.getWidth()>=a.dp(44)&&button.getHeight()>=a.dp(44));
                }
                assertNotNull(text(top(),AppLanguage.text(a,"Спасибо за поддержку")));
                TextView donate=(TextView)top().findViewWithTag("about.topAction");
                assertNotNull(donate);assertEquals(AppLanguage.text(a,"Стать первым в топе"),donate.getText().toString());
                assertNotNull(text(top(),AppLanguage.text(a,"Поддержать разработчика")));
            });capture("about-compact-"+theme+"-"+lang);
            main(()->((android.widget.ScrollView)top().findViewWithTag("about.scroll")).fullScroll(View.FOCUS_DOWN));idle();
            main(()->{View button=top().findViewWithTag("about.topAction");Rect r=new Rect();assertTrue("Top action must be reachable",button.getGlobalVisibleRect(r)&&r.height()>=button.getHeight()-1);});
            capture("about-compact-bottom-"+theme+"-"+lang);back();
        }
    }

    private void assertEnglishUi(View view){
        if(view instanceof TextView){
            String value=((TextView)view).getText().toString();
            assertFalse("Untranslated PNG label: "+value,value.matches("(?s).*[А-Яа-яЁё].*"));
        }
        if(view instanceof ViewGroup)for(int i=0;i<((ViewGroup)view).getChildCount();i++)assertEnglishUi(((ViewGroup)view).getChildAt(i));
    }

    public void testMoreMenuClearsToolsAndKeepsBottomGap()throws Exception{
        for(String lang:new String[]{"ru","en"}){
            AppLanguage.setMode(a,lang);
            main(()->{call(a,"buildUi",new Class<?>[]{});a.bindState();a.showPanel("more");});idle();
            main(()->{
                Rect menu=new Rect(),tools=new Rect(),navigation=new Rect(),online=new Rect();
                assertTrue(a.stage.findViewWithTag("more.entries").getGlobalVisibleRect(menu));
                assertTrue(a.undoBtn.getGlobalVisibleRect(tools));
                assertTrue(a.bottomNavigation.getGlobalVisibleRect(navigation));
                View entry=a.stage.findViewWithTag("more.online");
                assertTrue(entry.getGlobalVisibleRect(online));
                assertTrue("More menu overlaps floating tools",menu.top>=tools.bottom+a.dp(4));
                assertTrue("First entry must be completely visible",online.height()>=entry.getHeight()-1);
                assertEquals("More menu must keep the same bottom gap",a.dp(8),navigation.top-menu.bottom,a.dp(1));
            });capture(lang+"-more");
        }
    }
}
