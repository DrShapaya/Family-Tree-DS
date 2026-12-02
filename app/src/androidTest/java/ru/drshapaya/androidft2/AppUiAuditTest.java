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
import android.view.inspector.WindowInspector;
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
    void main(Runnable run){getInstrumentation().runOnMainSync(run);}
    Object field(Object o,String n){try{Field f=o.getClass().getDeclaredField(n);f.setAccessible(true);return f.get(o);}catch(Exception e){throw new AssertionError(e);}}
    Object call(Object o,String n,Class<?>[] types,Object...args){try{Method m=o.getClass().getDeclaredMethod(n,types);m.setAccessible(true);return m.invoke(o,args);}catch(Exception e){throw new AssertionError(e);}}
    void idle(){getInstrumentation().waitForIdleSync();SystemClock.sleep(650);}
    View top(){List<View> roots=WindowInspector.getGlobalWindowViews();return roots.get(roots.size()-1);}
    View text(View v,String value){if(v instanceof TextView && value.contentEquals(((TextView)v).getText()))return v;if(v instanceof ViewGroup)for(int i=0;i<((ViewGroup)v).getChildCount();i++){View r=text(((ViewGroup)v).getChildAt(i),value);if(r!=null)return r;}return null;}
    void click(String s){main(()->{View v=text(top(),s);assertNotNull(s,v);v.performClick();});idle();}
    void back(){getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK);idle();}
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
            for(int i=0;i<3 && WindowInspector.getGlobalWindowViews().size()>1;i++)back();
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
    public void testWizardMustRecheckEditingPermissionAtCommit()throws Exception{
        main(()->{a.state=new TreeState();a.bindState();a.quickStart();});idle();
        main(()->{EditText input=findEdit(top());assertNotNull(input);input.setText("Новая карточка");});click("Продолжить");
        main(()->a.onlineReadOnly=true);click("Создать дерево");capture("wizard-after-permission-revoked");
        assertTrue("Wizard replaced the tree after editing permission was revoked",a.state.people.isEmpty());
    }
    EditText findEdit(View v){if(v instanceof EditText)return (EditText)v;if(v instanceof ViewGroup)for(int i=0;i<((ViewGroup)v).getChildCount();i++){EditText found=findEdit(((ViewGroup)v).getChildAt(i));if(found!=null)return found;}return null;}
    public void testImportMustRecheckEditingPermissionAtCommit()throws Exception{
        TreeState before=a.state;TreeState incoming=new TreeState();incoming.addPerson("Импорт",4000,3000);
        main(()->call(field(a,"filesModule"),"confirmImportedTree",new Class<?>[]{TreeState.class,String.class,String.class},incoming,"audit.json",""));idle();
        main(()->{a.onlineReadOnly=true;top().findViewWithTag("appDialog.action.1").performClick();});idle();capture("import-after-permission-revoked");
        assertSame("Import replaced the tree after editing permission was revoked",before,a.state);
    }
}
