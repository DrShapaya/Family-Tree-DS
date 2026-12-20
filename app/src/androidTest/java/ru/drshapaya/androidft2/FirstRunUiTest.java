package ru.drshapaya.androidft2;

import android.app.Dialog;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.net.Uri;
import android.os.SystemClock;
import android.test.InstrumentationTestCase;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/** Real activity, wizard, import, editor and system intent regression scenarios. */
public final class FirstRunUiTest extends InstrumentationTestCase {
    private MainActivity activity;
    private TreeState original;
    private String originalLanguage;
    private boolean hadTraining, originalTraining;

    @Override protected void setUp() throws Exception {
        super.setUp();
        Context context = getInstrumentation().getTargetContext();
        originalLanguage = AppLanguage.mode(context);
        AppLanguage.setMode(context, AppLanguage.RUSSIAN);
        android.content.SharedPreferences prefs=context.getSharedPreferences("androidft-ui", 0);
        hadTraining=prefs.contains("training_offer_handled"); originalTraining=prefs.getBoolean("training_offer_handled",false);
        prefs.edit().putBoolean("training_offer_handled", true).commit();
        launch();
        main(() -> { original = TreeStateCopier.copy(activity.state); activity.showPanel(""); });
    }

    private void launch() {
        Context context = getInstrumentation().getTargetContext();
        activity = (MainActivity) getInstrumentation().startActivitySync(new Intent(context, MainActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
        TestStartup.await(getInstrumentation(), activity);
        SystemClock.sleep(1200);
    }

    @Override protected void tearDown() throws Exception {
        if (activity != null) {
            java.util.concurrent.CountDownLatch saved=new java.util.concurrent.CountDownLatch(1);
            main(() -> {
                for (View root : TestWindowRoots.views()) {
                    if (root != activity.getWindow().getDecorView()) root.dispatchKeyEvent(
                        new android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_BACK));
                }
                activity.state = original;
                activity.applyStateSettings();
                ((TreeSaveCoordinator)field(activity,"saveCoordinator")).saveThen(ok -> saved.countDown());
            });
            saved.await(15,java.util.concurrent.TimeUnit.SECONDS);
            main(() -> activity.finish());
            getInstrumentation().waitForIdleSync();
        }
        android.content.SharedPreferences.Editor restore=getInstrumentation().getTargetContext().getSharedPreferences("androidft-ui",0).edit();
        if(hadTraining)restore.putBoolean("training_offer_handled",originalTraining);else restore.remove("training_offer_handled");
        restore.commit();
        AppLanguage.setMode(getInstrumentation().getTargetContext(), originalLanguage);
        super.tearDown();
    }

    private void empty() { main(() -> { activity.state = new TreeState(); activity.applyStateSettings(); activity.bindState(); activity.showPanel(""); }); idle(); }
    private void main(Runnable run) { getInstrumentation().runOnMainSync(run); }
    private void idle() { getInstrumentation().waitForIdleSync(); SystemClock.sleep(400); }
    private View start() { return activity.stage.findViewWithTag("treeStart.actions"); }
    private boolean startVisible() { return start().getVisibility() == View.VISIBLE; }
    private static Object field(Object target, String name) {
        try { Field f=target.getClass().getDeclaredField(name); f.setAccessible(true); return f.get(target); }
        catch (Exception e) { throw new AssertionError(e); }
    }
    private static Object invoke(Object target, String name, Class<?>[] types, Object... args) {
        try { Method m=target.getClass().getDeclaredMethod(name, types); m.setAccessible(true); return m.invoke(target,args); }
        catch (Exception e) { throw new AssertionError(e); }
    }
    private View root() { List<View> roots=TestWindowRoots.views(); return roots.get(roots.size()-1); }
    private View text(View root, String value) {
        if (root instanceof TextView && value.contentEquals(((TextView)root).getText())) return root;
        if (root instanceof ViewGroup) for (int i=0;i<((ViewGroup)root).getChildCount();i++) {
            View result=text(((ViewGroup)root).getChildAt(i),value); if(result!=null)return result;
        }
        return null;
    }
    private void click(String value) { main(() -> { View v=text(root(),value); assertNotNull(value,v); v.performClick(); }); idle(); }
    private void back() { TestWindowRoots.pressBack(getInstrumentation()); idle(); }
    private void await(BooleanSupplier predicate) {
        long deadline=SystemClock.uptimeMillis()+20000; boolean[] done={false};
        while(SystemClock.uptimeMillis()<deadline) { main(() -> done[0]=predicate.getAsBoolean()); if(done[0])return; SystemClock.sleep(50); }
        fail("Timed out waiting for UI");
    }
    private void screenshot(String name) throws Exception {
        idle(); Bitmap bitmap=getInstrumentation().getUiAutomation().takeScreenshot(); assertNotNull(bitmap);
        File directory=new File(activity.getExternalFilesDir(null),"ui283"); directory.mkdirs();
        try(FileOutputStream output=new FileOutputStream(new File(directory,name+".png"))) { bitmap.compress(Bitmap.CompressFormat.PNG,100,output); }
        bitmap.recycle();
    }
    private Person starter() {
        Person p=activity.state.addPerson("Иван Тест",4000,3000);
        invoke(activity,"clearLastPerson",new Class<?>[]{Person.class},p);
        activity.bindState(); return p;
    }

    public void testEmptyPlaceholderPersistencePartialAndReadOnly() throws Exception {
        empty(); assertTrue(startVisible()); assertFalse(activity.canPromptReview());
        screenshot("start-empty-light-ru");
        main(() -> { starter(); activity.treeView.fit(); }); idle();
        assertTrue(startVisible());
        assertTrue(activity.state.needsTreeStart());
        TreeState restored=activity.store.parse(activity.store.exportText(activity.state));
        assertTrue(restored.needsTreeStart());
        main(() -> { activity.state=restored; activity.bindState(); }); idle();
        assertStarterDoesNotOverlapActions();
        screenshot("start-placeholder-light-ru");
        int[] cardXY=new int[2]; activity.treeView.getLocationOnScreen(cardXY);
        float cardScale=(Float)field(activity.treeView,"scale");
        float cardX=cardXY[0]+(Float)field(activity.treeView,"offsetX")+(activity.state.selectedPerson().x+100)*cardScale;
        float cardY=cardXY[1]+(Float)field(activity.treeView,"offsetY")+(activity.state.selectedPerson().y+70)*cardScale;
        long tap=SystemClock.uptimeMillis();
        getInstrumentation().sendPointerSync(android.view.MotionEvent.obtain(tap,tap,android.view.MotionEvent.ACTION_DOWN,cardX,cardY,0));
        getInstrumentation().sendPointerSync(android.view.MotionEvent.obtain(tap,tap+80,android.view.MotionEvent.ACTION_UP,cardX,cardY,0));
        idle();
        assertNotNull("Starter card tap must open the regular editor",field(field(activity,"editorModule"),"currentPersonDialog"));
        back(); assertTrue(activity.state.needsTreeStart());
        main(() -> { activity.recordUndo("partial"); activity.state.selectedPerson().bornYear="1987"; activity.saveOnly(); activity.bindState(); });
        assertFalse(startVisible());
        main(() -> invoke(field(activity,"historyModule"),"undo",new Class<?>[]{})); idle();
        assertTrue(startVisible());
        main(() -> { activity.onlineReadOnly=true; activity.refreshLockUi(); });
        assertFalse(startVisible());
        main(() -> { activity.onlineReadOnly=false; activity.refreshLockUi(); activity.state.selectedPerson().starterPlaceholder=false; activity.bindState(); });
        assertFalse(startVisible());
        main(() -> invoke(activity,"deleteWholeTree",new Class<?>[]{})); idle(); assertTrue(startVisible());
        java.util.concurrent.CountDownLatch saved=new java.util.concurrent.CountDownLatch(1);
        main(() -> ((TreeSaveCoordinator)field(activity,"saveCoordinator")).saveThen(ok -> {
            assertTrue("Empty tree must be saved",ok); saved.countDown();
        }));
        assertTrue(saved.await(15,java.util.concurrent.TimeUnit.SECONDS));
        main(() -> activity.finish()); idle();
        launch();
        assertTrue("Restart must load the empty tree",activity.state.people.isEmpty());
        assertTrue("Restart must show start actions",startVisible());
    }

    public void testWizardCancellationReplacementAndUndo() throws Exception {
        empty(); main(() -> activity.quickStart()); idle();
        assertNotNull(text(root(),"Начнём с вашей карточки"));
        assertTrue(activity.state.people.isEmpty()); assertFalse(activity.canPromptReview());
        click("Отмена"); assertTrue(startVisible()); assertTrue(activity.state.people.isEmpty());
        main(() -> { activity.state.addPerson("Реальный человек",4000,3000); activity.bindState(); });
        main(() -> activity.quickStart()); idle();
        assertNotNull(text(root(),"Создать новое дерево?")); back();
        assertEquals("Реальный человек",activity.state.selectedPerson().name);
        main(() -> {
            Person child=activity.state.selectedPerson();
            Person parent=activity.state.addPerson("Реальный родственник",4000,2780);
            activity.state.addRelation("parent",parent.id,child.id);
            activity.state.selectedId=child.id; activity.bindState();
        });
        main(() -> activity.quickStart()); idle(); click("Продолжить"); click("Отмена");
        assertEquals("Реальный человек",activity.state.selectedPerson().name);
        assertEquals(2,activity.state.people.size()); assertEquals(1,activity.state.links.size());
        main(() -> activity.quickStart()); idle(); click("Продолжить");
        main(() -> {
            List<EditText> fields=new ArrayList<>(); edits(root(),fields); fields.get(0).setText("Анна Тест");
        });
        click("Продолжить"); click("Создать дерево");
        assertEquals("Анна Тест",activity.state.selectedPerson().name); assertFalse(startVisible());
        main(() -> invoke(field(activity,"historyModule"),"undo",new Class<?>[]{}));
        assertEquals("Реальный человек",activity.state.selectedPerson().name);
    }
    private void edits(View view,List<EditText> result) {
        if(view instanceof EditText)result.add((EditText)view);
        if(view instanceof ViewGroup)for(int i=0;i<((ViewGroup)view).getChildCount();i++)edits(((ViewGroup)view).getChildAt(i),result);
    }

    private void assertStarterDoesNotOverlapActions() {
        Rect actions=new Rect(); start().getGlobalVisibleRect(actions);
        int[] location=new int[2]; activity.treeView.getLocationOnScreen(location);
        float scale=(Float)field(activity.treeView,"scale"), offset=(Float)field(activity.treeView,"offsetY");
        float cardHeight=(Float)invoke(activity.treeView,"cardHeightWorld",new Class<?>[]{});
        Person p=activity.state.selectedPerson();
        assertTrue("Starter card must stay above actions", location[1]+offset+(p.y+cardHeight)*scale<actions.top);
        assertTrue("Starter card must stay below top controls", offset+p.y*scale>=activity.dp(68));
    }

    private void assertStartButtonsVisible() {
        View button=text(start(),AppLanguage.text(activity,"Импортировать дерево")); assertNotNull(button);
        int[] buttonXY=new int[2], hostXY=new int[2];
        button.getLocationOnScreen(buttonXY); start().getLocationOnScreen(hostXY);
        assertTrue("Import button must fit without scrolling",buttonXY[1]+button.getHeight()<=hostXY[1]+start().getHeight());
    }

    public void testImportCancelAndRealSinglePersonImport() throws Exception {
        empty(); main(() -> starter()); idle();
        MainActivityFiles files=(MainActivityFiles)field(activity,"filesModule");
        main(() -> activity.openImport()); idle(); back();
        assertTrue("Cancelling import source selection must preserve the starter",activity.state.needsTreeStart());
        main(() -> { Dialog dialog=(Dialog)invoke(files,"confirmImportedTree",new Class<?>[]{TreeState.class,String.class,String.class},new TreeState(),"cancel.json",""); dialog.cancel(); });
        assertTrue(activity.state.needsTreeStart());
        TreeState imported=new TreeState(); Person p=new Person("imported"); p.name="Первый человек"; p.starterPlaceholder=true;
        p.x=4000; p.y=3000; imported.people.put(p.id,p); imported.rootId=p.id;
        File input=new File(activity.getCacheDir(),"start-import.json");
        try(FileOutputStream output=new FileOutputStream(input)) { output.write(activity.store.exportText(imported).getBytes("UTF-8")); }
        main(() -> files.importFromUri(Uri.fromFile(input)));
        await(() -> field(files,"importConfirmation")!=null);
        main(() -> { Dialog dialog=(Dialog)field(files,"importConfirmation"); dialog.getWindow().getDecorView().findViewWithTag("appDialog.action.1").performClick(); });
        await(() -> activity.state.people.containsKey("imported")); idle();
        assertFalse(startVisible()); assertFalse(activity.state.needsTreeStart());
        assertFalse(activity.state.people.get("imported").starterPlaceholder);
    }

    public void testMenuShareAndFirstStory() throws Exception {
        empty(); main(() -> { activity.state.addPerson("Частные данные",4000,3000); activity.bindState(); activity.showPanel("view"); }); idle();
        assertNull(text(activity.viewPanel,"Быстрый старт"));
        assertNotNull(text(activity.viewPanel,"Отображение ветки"));
        screenshot("tree-menu-after");
        int[] panelBottoms=new int[3];
        View[] panels={activity.viewPanel,activity.cardPanel,activity.linksPanel};
        String[] names={"view","card","links"};
        for(int i=0;i<panels.length;i++) {
            final int index=i;
            main(() -> activity.showPanel(names[index])); idle();
            int[] xy=new int[2]; panels[i].getLocationOnScreen(xy);
            panelBottoms[i]=xy[1]+panels[i].getHeight();
            screenshot("menu-bottom-"+names[i]);
        }
        assertEquals(panelBottoms[0],panelBottoms[1]); assertEquals(panelBottoms[0],panelBottoms[2]);
        android.widget.LinearLayout rows=(android.widget.LinearLayout)((android.widget.ScrollView)activity.viewPanel.getChildAt(0)).getChildAt(0);
        assertEquals(activity.dp(8),((ViewGroup.MarginLayoutParams)rows.getChildAt(rows.getChildCount()-1).getLayoutParams()).bottomMargin);
        main(() -> activity.showPanel("view")); idle();
        int newHeight=activity.viewPanel.getHeight();
        // Recreate the removed row with the original factory to measure the previous layout.
        main(() -> rows.addView((View)invoke(activity,"menuRow",
            new Class<?>[]{int.class,String.class,String.class,View.OnClickListener.class},
            R.drawable.ic_menu_add_person,"Быстрый старт",
            "Создаёт новое дерево за несколько шагов: вы, родители, бабушки и дедушки. Текущее дерево будет заменено после подтверждения.",
            (View.OnClickListener)v -> {})));
        idle(); int oldHeight=activity.viewPanel.getHeight(); screenshot("tree-menu-before-row-recreated");
        assertEquals(activity.dp(64),oldHeight-newHeight);
        File metrics=new File(activity.getExternalFilesDir(null),"ui283/menu-heights.txt");
        try(FileOutputStream output=new FileOutputStream(metrics)) {
            output.write(("Before (original row recreated): "+oldHeight+" px\nAfter: "+newHeight+" px\nReduction: "+(oldHeight-newHeight)+" px / 64 dp\nPanel bottoms (tree/card/links): "+java.util.Arrays.toString(panelBottoms)+"\n").getBytes("UTF-8"));
        }
        main(() -> rows.removeViewAt(rows.getChildCount()-1)); idle();
        main(() -> { activity.showPanel(""); activity.openPersonEditor(); }); idle();
        click("Память · 0");
        assertNotNull(text(root(),"Добавить первую историю"));
        screenshot("first-story-empty");
        click("Добавить первую историю");
        main(() -> {
            Object editor=field(activity,"editorModule");
            EditText body=(EditText)field(editor,"currentMemoryTextInput");
            assertEquals("",body.getText().toString()); body.setText("Наша первая прогулка.");
        }); click("Добавить");
        assertEquals(1,activity.state.selectedPerson().memories.size());
        assertEquals("Наша первая прогулка.",activity.state.selectedPerson().memories.get(0).text);
        assertNull(text(root(),"Добавить первую историю"));
        main(() -> {
            Person person=activity.state.selectedPerson();
            invoke(field(activity,"editorModule"),"removeMemory",new Class<?>[]{String.class,String.class},person.id,person.memories.get(0).id);
        }); idle();
        assertNotNull("Removing the last story must restore the empty action",text(root(),"Добавить первую историю"));
        back(); back();
        Intent share=MainActivityAbout.appShareIntent(activity);
        assertEquals(Intent.ACTION_SEND,share.getAction()); assertEquals("text/plain",share.getType());
        assertEquals(1,share.getExtras().size()); assertNull(share.getClipData());
        assertTrue(share.getStringExtra(Intent.EXTRA_TEXT).contains(MainActivityAbout.STORE_URL));
        assertFalse(share.getStringExtra(Intent.EXTRA_TEXT).contains("Частные данные"));
        main(() -> invoke(field(activity,"aboutModule"),"open",new Class<?>[]{})); idle();
        screenshot("about-app-actions"); main(() -> root().findViewWithTag("about.share").performClick()); idle();
        SystemClock.sleep(600); screenshot("app-share-system"); back();
        if (android.os.Build.VERSION.SDK_INT < 26) {
            // ActivityMonitor.onStartActivity(Intent) was added in API 26.
            // Exercise the button here; API 36 also asserts the dispatched URI.
            main(() -> root().findViewWithTag("about.rate").performClick());
            idle();
            return;
        }
        Intent[] web={null};
        Instrumentation.ActivityMonitor monitor=new Instrumentation.ActivityMonitor() {
            @Override public Instrumentation.ActivityResult onStartActivity(Intent intent) {
                if(Intent.ACTION_VIEW.equals(intent.getAction()) && intent.getPackage()==null) web[0]=new Intent(intent);
                return null;
            }
        };
        getInstrumentation().addMonitor(monitor);
        main(() -> root().findViewWithTag("about.rate").performClick()); idle();
        assertNotNull("Missing RuStore must fall back to a web intent",web[0]);
        assertEquals(MainActivityAbout.STORE_URL,web[0].getDataString());
        screenshot("rate-web-fallback");
        getInstrumentation().removeMonitor(monitor); back(); back();
    }

    public void testCaptureThemesAndLanguages() throws Exception {
        empty();
        for(String theme:new String[]{"light","dark","clean"}) for(String language:new String[]{"ru","en"}) {
            AppLanguage.setMode(activity,language);
            main(() -> {
                activity.theme=theme; activity.state.theme=theme;
                AppThemePalette.setDark("dark".equals(theme)); AppThemePalette.setClean("clean".equals(theme));
                invoke(activity,"buildUi",new Class<?>[]{}); activity.bindState(); activity.showPanel("");
            }); idle();
            assertTrue(startVisible()); assertStartButtonsVisible(); screenshot("start-empty-"+theme+"-"+language);
            main(() -> { starter(); activity.treeView.fit(); }); idle();
            assertTrue(startVisible()); assertStartButtonsVisible(); screenshot("start-placeholder-"+theme+"-"+language);
            assertStarterDoesNotOverlapActions();
            main(() -> { activity.state.people.clear(); activity.bindState(); });
        }
    }
}
