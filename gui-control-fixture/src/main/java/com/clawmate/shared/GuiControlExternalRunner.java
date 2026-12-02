package com.clawmate.shared;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityNodeInfo;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Separate SDK-only actor; no mock service, shared static state or target process restart. */
public class GuiControlExternalRunner extends Instrumentation {
    private UiAutomation ui;
    private boolean confirmOrderPreview;
    private boolean collectOnly;
    private boolean collectBatch;
    private static final String DEFAULT_HOST = "com.clawmate.shared";
    private static final String ISOLATED_HOST = "com.clawmate.shared.guicollect";
    private static final String FIXTURE = "com.clawmate.gui.fixture";
    private String host;
    private void progress(String stage){Log.i("ClawMateGuiActor",stage);Bundle value=new Bundle();value.putString("guiControlStage",stage);sendStatus(2,value);}
    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        host = args == null ? DEFAULT_HOST : args.getString("guiControlHost", DEFAULT_HOST);
        confirmOrderPreview = args != null && "true".equals(args.getString("orderPreview"))
                && "com.clawmate.shared.dsh".equals(host) && getTargetContext().getFileStreamPath("collection-fixture").isFile();
        if (args == null || !"true".equals(args.getString("guiControlGranted")) ||
                !(DEFAULT_HOST.equals(host) || ISOLATED_HOST.equals(host) || confirmOrderPreview)) {
            Bundle result = new Bundle();
            result.putString("scenarioPassed", "false");
            finish(Activity.RESULT_CANCELED, result);
            return;
        }
        collectOnly = "true".equals(args.getString("guiCollectionFixture"));
        collectBatch = "true".equals(args.getString("guiCollectionBatch"));
        start();
    }
    private void check(boolean value,String message){if(!value)throw new AssertionError(message);}
    private void shell(String command) {
        try(ParcelFileDescriptor.AutoCloseInputStream input=new ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command))){byte[] bytes=new byte[4096];while(input.read(bytes)!=-1){}}
        catch(Exception failure){throw new RuntimeException(failure);}
    }
    private boolean allowed(AccessibilityNodeInfo root){if(root==null)return false;String pkg=String.valueOf(root.getPackageName());return host.equals(pkg)||FIXTURE.equals(pkg);}
    private boolean matches(AccessibilityNodeInfo node,String text,boolean exact) {
        String label=String.valueOf(node.getText()),description=String.valueOf(node.getContentDescription());
        return node.isVisibleToUser() && (exact?(text.equals(label)||text.equals(description)):(label.contains(text)||description.contains(text)));
    }
    private AccessibilityNodeInfo find(AccessibilityNodeInfo root,String text,boolean exact) {
        if(root==null)return null;
        if(matches(root,text,exact))return root;
        // Ask the app to search locally instead of issuing a Binder request for every child.
        for(AccessibilityNodeInfo node:root.findAccessibilityNodeInfosByText(text))
            if(matches(node,text,exact))return node;
        return null;
    }
    private AccessibilityNodeInfo owned(String text,boolean exact) {
        Log.i("ClawMateGuiActor","Reading owned node: clear cache");
        if(android.os.Build.VERSION.SDK_INT>=33)ui.clearCache();
        Log.i("ClawMateGuiActor","Reading owned node: root");
        AccessibilityNodeInfo root=ui.getRootInActiveWindow(),found=allowed(root)?find(root,text,exact):null;
        if(found!=null)return found;
        Log.i("ClawMateGuiActor","Reading owned node: windows");
        for(AccessibilityWindowInfo window:ui.getWindows()){root=window.getRoot();if(allowed(root)){found=find(root,text,exact);if(found!=null)return found;}}
        return null;
    }
    private void await(String message,BooleanSupplier ready) {
        long deadline=SystemClock.elapsedRealtime()+15000;
        while(SystemClock.elapsedRealtime()<deadline){if(ready.getAsBoolean())return;SystemClock.sleep(300);}
        throw new AssertionError(message);
    }
    private void tap(float x,float y){check(allowed(ui.getRootInActiveWindow()),"Refusing test input outside host/fixture");shell("input tap "+(int)x+" "+(int)y);SystemClock.sleep(180);}
    private void click(String text,boolean exact){
        progress("Looking for: "+text);
        await("Missing UI: "+text,()->{
            AccessibilityNodeInfo node=owned(text,exact);
            if(node==null)return false;
            check(allowed(node),"Refusing node action outside host/fixture");
            check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK),"Node refused click: "+text);
            progress("Actor node click returned: "+text);
            SystemClock.sleep(350);
            return true;
        });
    }
    private AccessibilityWindowInfo fixtureWindow() {
        for(AccessibilityWindowInfo window:ui.getWindows()){AccessibilityNodeInfo root=window.getRoot();if(window.getType()==AccessibilityWindowInfo.TYPE_APPLICATION && root!=null && FIXTURE.equals(String.valueOf(root.getPackageName())))return window;}
        return null;
    }
    private String fixtureState(){AccessibilityWindowInfo window=fixtureWindow();AccessibilityNodeInfo node=window==null?null:find(window.getRoot(),"Fixture scroll offset:",false);return node==null?"":String.valueOf(node.getContentDescription());}
    private void setup() {
        shell("am start -n " + host + "/com.clawmate.platform.gui.GuiControlSetupActivity");
        SystemClock.sleep(750);
        await("Native control settings did not open", () -> owned("ClawMate control status", true) != null);
    }
    private void waitForPanel(String label) {
        await("Fixture control panel missing", () -> {
            AccessibilityNodeInfo root = ui.getRootInActiveWindow();
            if (root != null && "com.oplus.securitypermission".equals(String.valueOf(root.getPackageName())) &&
                    find(root, "ClawMate", true) != null && find(root, "ClawMate GUI Fixture", false) != null) {
                AccessibilityNodeInfo allow = find(root, "仅本次允许", true);
                if (allow != null) {
                    if (!allow.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        Rect bounds = new Rect();
                        allow.getBoundsInScreen(bounds);
                        check(!bounds.isEmpty(), "ColorOS fixture launch confirmation has no visible bounds");
                        shell("input tap " + bounds.centerX() + " " + bounds.centerY());
                    }
                    SystemClock.sleep(300);
                }
            }
            return owned(label, true) != null;
        });
    }
    private void verifyEmptyHistory() {
        click("查看本机采集记录", true);
        await("Expected empty collection history", () -> owned("暂无记录。", false) != null);
        click("关闭", true);
    }
    private void beginCollection() {
        click("选择应用并开始采集", true);
        click("ClawMate GUI Fixture\ncom.clawmate.gui.fixture", true);
        click("打开并开始会话", true);
        waitForPanel("停止采集");
        SystemClock.sleep(1500);
    }
    private void verifyCollection() {
        verifyEmptyHistory();
        beginCollection();
        AccessibilityWindowInfo target = fixtureWindow();
        check(target != null, "Fixture window missing");
        AccessibilityNodeInfo edit = find(target.getRoot(), "Fixture editable value", true);
        check(edit != null && edit.isEditable(), "Editable test node missing");
        click("采集当前页", true);
        await("Collection preview missing", () -> owned("采集预览：ClawMate GUI Fixture", true) != null);
        click("取消", true);
        setup();
        verifyEmptyHistory();
        beginCollection();
        click("采集当前页", true);
        click("保存到本机", true);
        setup();
        click("查看本机采集记录", true);
        click("ClawMate GUI Fixture · ", false);
        AccessibilityNodeInfo hostRoot = ui.getRootInActiveWindow();
        check(hostRoot != null && host.equals(String.valueOf(hostRoot.getPackageName())), "History window missing");
        check(find(hostRoot, "Fixture row 0", false) != null, "Saved text missing");
        check(find(hostRoot, "Fixture editable value", false) == null, "Editable text was saved");
        check(find(hostRoot, "Fixture row 39", false) == null, "Offscreen text was saved");
        click("删除记录", true);
        click("删除", true);
        verifyEmptyHistory();
    }
    private void verifyBatchCollection() {
        verifyEmptyHistory();
        beginCollection();
        AccessibilityWindowInfo target = fixtureWindow();
        check(target != null, "Fixture window missing");
        Set<String> initialRows = new HashSet<>();
        for (AccessibilityNodeInfo row : target.getRoot().findAccessibilityNodeInfosByText("Fixture row ")) {
            if (row.isVisibleToUser() && row.getText() != null) initialRows.add(row.getText().toString());
        }
        check(initialRows.contains("Fixture row 0"), "Fixture must start at the top");

        click("采集最多3页", true);
        await("Batch preview did not show three pages", () -> owned("3 页 · ", false) != null);
        AccessibilityNodeInfo body = owned("Fixture row 0", false);
        check(body != null && body.getText() != null, "Batch preview text missing");
        List<String> lines = Arrays.asList(body.getText().toString().split("\n"));
        check(new HashSet<>(lines).size() == lines.size(), "Batch preview contains duplicate lines");
        check(lines.stream().anyMatch(line -> line.startsWith("Fixture row ") && !initialRows.contains(line)),
                "Batch preview did not include rows beyond the starting screen");
        check(!lines.contains("Fixture editable value"), "Batch included editable text");
        check(fixtureState().matches("Fixture scroll offset: [1-9][0-9]*, count: 0"),
                "Batch must scroll without clicking fixture controls");
        click("保存到本机", true);
        setup();
        click("查看本机采集记录", true);
        click("ClawMate GUI Fixture · ", false);
        await("Saved batch lost its page count", () -> owned("3 页 · ", false) != null);
        AccessibilityNodeInfo saved = owned("Fixture row 0", false);
        check(saved != null && lines.equals(Arrays.asList(String.valueOf(saved.getText()).split("\n"))),
                "Saved batch differs from the confirmed preview");
        click("删除记录", true);
        click("删除", true);
        verifyEmptyHistory();

        beginCollection();
        click("采集最多3页", true);
        shell("input keyevent KEYCODE_HOME");
        await("Leaving the fixture did not stop collection", () -> owned("停止采集", true) == null);
        setup();
        verifyEmptyHistory();
    }
    @Override public void onStart() {
        Thread scenario=Thread.currentThread();
        Thread diagnostic=new Thread(()->{SystemClock.sleep(25000);StringBuilder stack=new StringBuilder();for(StackTraceElement frame:scenario.getStackTrace())stack.append(frame).append('\n');Log.i("ClawMateGuiActor","25-second actor stack: "+stack);},"fixture-diagnostic");diagnostic.setDaemon(true);diagnostic.start();
        Bundle result=new Bundle();boolean passed=false;
        try {
            progress("Connecting SDK automation without suppressing the actual service");
            ui=getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
            progress("Connected automation; opening native settings");
            AccessibilityServiceInfo info=ui.getServiceInfo();info.flags|=AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;ui.setServiceInfo(info);
            if (confirmOrderPreview) {
                long deadline = SystemClock.elapsedRealtime() + 120000;
                while (SystemClock.elapsedRealtime() < deadline) {
                    ui.clearCache();
                    for (AccessibilityWindowInfo window : ui.getWindows()) {
                        AccessibilityNodeInfo root = window.getRoot();
                        if (root == null || !host.contentEquals(String.valueOf(root.getPackageName()))) continue;
                        if (find(root, "采集预览 · ClawMate GUI Fixture", true) == null ||
                                find(root, "VC-731", false) == null || find(root, "42.80", false) == null) continue;
                        AccessibilityNodeInfo button = find(root, "保存到本机", true);
                        if (button != null && button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                            progress("Confirmed synthetic order VC-731, amount 42.80 in the host preview");
                            SystemClock.sleep(2000);
                            result.putString("scenarioPassed", "true");
                            passed = true;
                            return;
                        }
                    }
                    SystemClock.sleep(350);
                }
                throw new AssertionError("Synthetic order preview missing");
            }
            setup();await("Real service did not connect",()->{AccessibilityNodeInfo status=owned("ClawMate control status",true);return status!=null && String.valueOf(status.getText()).contains("无障碍服务已连接");});
            if (collectOnly || collectBatch) {
                if (collectBatch) verifyBatchCollection(); else verifyCollection();
                passed = true;
                result.putString("scenarioPassed", "true");
                result.putString("guiCollectionFixture", collectBatch
                        ? "Three-page real scrolling, deduplicated preview and save, deletion, and Home cancellation"
                        : "Real exact-app text preview, cancel, save, filtering and deletion");
                sendStatus(2, result);
                return;
            }
            progress("Actual service connected; selecting only synthetic fixture");
            SystemClock.sleep(1000);click("选择应用并开启手动控制",true);
            click("ClawMate GUI Fixture\ncom.clawmate.gui.fixture",true);
            check(owned("仅允许 com.clawmate.gui.fixture，",false)!=null,"Picker did not select exact fixture package");click("打开并开始会话",true);
            waitForPanel("停止控制");
            progress("Exact fixture foreground with visible control panel");
            // Let the system launch animation finish before recording screen geometry.
            SystemClock.sleep(1500);
            check(fixtureState().endsWith("count: 0"),"Synthetic fixture not in initial state");
            AccessibilityWindowInfo target=fixtureWindow();Rect frame=new Rect();target.getBoundsInScreen(frame);
            AccessibilityNodeInfo increment=find(target.getRoot(),"Increment fixture",true);check(increment!=null,"Fixture button missing");Rect button=new Rect();increment.getBoundsInScreen(button);
            click("截图 / 点按",true);await("Real window preview missing",()->owned("跨应用本机截图预览",true)!=null);
            SystemClock.sleep(1000);
            Rect preview=new Rect();owned("跨应用本机截图预览",true).getBoundsInScreen(preview);
            float scale=Math.min((float)preview.width()/frame.width(),(float)preview.height()/frame.height());
            tap(preview.left+(preview.width()-frame.width()*scale)/2+(button.exactCenterX()-frame.left)*scale,
                preview.top+(preview.height()-frame.height()*scale)/2+(button.exactCenterY()-frame.top)*scale);
            click("确认执行",true);await("Screenshot-mapped confirmed tap did not increment fixture",()->fixtureState().endsWith("count: 1"));
            progress("Real screenshot-mapped confirmed tap incremented fixture");
            SystemClock.sleep(1300);String before=fixtureState();click("向上滑动",true);click("取消",true);SystemClock.sleep(1300);check(before.equals(fixtureState()),"Cancelled swipe changed fixture");
            click("向上滑动",true);click("确认执行",true);await("Confirmed swipe did not scroll fixture",()->{Matcher matcher=Pattern.compile("offset: ([0-9]+)").matcher(fixtureState());return matcher.find() && Integer.parseInt(matcher.group(1))>0;});
            shell("input keyevent KEYCODE_HOME");await("Leaving allowed app did not remove control panel",()->owned("停止控制",true)==null);
            passed=true;result.putString("scenarioPassed","true");result.putString("guiControlFixture","Real system-bound service, exact fixture picker, window preview/mapped tap/count, swipe cancellation/completion and Home-stop; no private app/cloud/image export");sendStatus(2,result);
        } catch(Throwable failure) {
            result.putString("scenarioPassed","false");result.putString("stream",Log.getStackTraceString(failure));
            if (!confirmOrderPreview) try{setup();AccessibilityNodeInfo status=owned("ClawMate control status",true);result.putString("guiControlFailure",status==null?"No host status":String.valueOf(status.getText()));}catch(Throwable ignored){}
        } finally {
            if (!confirmOrderPreview) try{setup();click("停止控制会话",true);}catch(Throwable ignored){}
            finish(passed?Activity.RESULT_OK:Activity.RESULT_CANCELED,result);
        }
    }
}
