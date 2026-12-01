package com.zhangnew.wechatmultiwebview;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Intent;
import android.util.Log;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

public class XposedMain extends XposedModule {

    public static String LOG_TAG = "Xposed-WeChatMultiWebview";

    private static final Set<String> MULTI_WINDOW_ACTIVITIES = new HashSet<>(Arrays.asList(
            "com.tencent.mm.plugin.brandservice.ui.timeline.preload.ui.TmplWebViewMMUI",
            "com.tencent.mm.plugin.appbrand.ui.AppBrandUI",
            "com.tencent.mm.plugin.webview.ui.tools.MMWebViewUI",
            "com.tencent.mm.plugin.webview.ui.tools.WebViewUI",
            "com.tencent.mm.plugin.webview.ui.tools.preload.TmplWebViewTooLMpUI",
            "com.tencent.mm.plugin.brandservice.ui.timeline.preload.ui.TmplWebViewTooLMpUI"
    ));

    // 微信主界面，窗口内跳转到它们不拦截
    private static final Set<String> MAIN_UI_ACTIVITIES = new HashSet<>(Arrays.asList(
            "com.tencent.mm.ui.LauncherUI",
            "com.tencent.mm.plugin.brandservice.ui.flutter.BizFlutterTLFlutterViewActivity"
    ));

    private volatile WeakReference<Activity> currentActivity = new WeakReference<>(null);
    private final Set<Integer> documentTaskIds = Collections.synchronizedSet(new HashSet<>());

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        if (!param.getPackageName().equals("com.tencent.mm")) return;

        hookExecStartActivity();
        hookActivityResume();
    }

    private void hookExecStartActivity() {
        // 所有 Activity 启动最终都走 Instrumentation.execStartActivity，
        // 评论区图片等页面正是走这条路径带 NEW_TASK 跳到主任务的
        for (Method method : Instrumentation.class.getDeclaredMethods()) {
            if (!"execStartActivity".equals(method.getName())) continue;
            Class<?>[] types = method.getParameterTypes();
            int intentIdx = -1;
            int targetIdx = -1;
            int requestCodeIdx = -1;
            for (int i = 0; i < types.length; i++) {
                if (types[i] == Intent.class && intentIdx < 0) intentIdx = i;
                else if (types[i] == Activity.class && targetIdx < 0) targetIdx = i;
                else if (types[i] == int.class && requestCodeIdx < 0) requestCodeIdx = i;
            }
            if (intentIdx < 0) continue;
            final int fi = intentIdx;
            final int ft = targetIdx;
            final int fc = requestCodeIdx;
            try {
                hook(method).intercept(chain -> handleExecStart(chain, fi, ft, fc));
            } catch (Throwable t) {
                Log.e(LOG_TAG, "Failed to hook execStartActivity/" + types.length, t);
            }
        }
    }

    private void hookActivityResume() {
        try {
            Method method = Instrumentation.class.getDeclaredMethod("callActivityOnResume", Activity.class);
            hook(method).intercept(chain -> {
                Object result = chain.proceed();
                record((Activity) chain.getArg(0));
                return result;
            });
        } catch (Throwable t) {
            Log.e(LOG_TAG, "Failed to hook callActivityOnResume", t);
        }
    }

    private Object handleExecStart(XposedInterface.Chain chain, int intentIdx, int targetIdx, int requestCodeIdx) throws Throwable {
        Intent intent = (Intent) chain.getArg(intentIdx);
        Activity target = targetIdx >= 0 ? (Activity) chain.getArg(targetIdx) : null;
        int requestCode = requestCodeIdx >= 0 ? (Integer) chain.getArg(requestCodeIdx) : -1;

        ComponentName component = intent.getComponent();
        String cls = component == null ? null : component.getClassName();
        Activity top = currentActivity.get();

        if (cls != null && isInDocumentWindow(top) && !MAIN_UI_ACTIVITIES.contains(cls)) {
            int flags = intent.getFlags();
            int jumpMask = Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                    | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TASK;
            if ((flags & jumpMask) != 0) {
                intent.setFlags(flags & ~jumpMask);
                if (target != top) {
                    if (requestCode < 0) {
                        // 从应用上下文/其它任务发起：改由文章窗口启动，留在当前窗口
                        Log.d(LOG_TAG, "relaunch in window: " + cls);
                        top.startActivity(intent);
                        return null;
                    }
                    // 需要返回结果无法转移启动方，退化为独立窗口，关闭后仍回到文章
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
                    Log.d(LOG_TAG, "nested window: " + cls);
                    return chain.proceed();
                }
                Log.d(LOG_TAG, "strip task flags: " + cls);
            }
            return chain.proceed();
        }

        if (cls != null && MULTI_WINDOW_ACTIVITIES.contains(cls)) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
            Log.d(LOG_TAG, "open in new task: " + cls);
        }
        return chain.proceed();
    }

    private void record(Activity activity) {
        if (activity == null) return;
        currentActivity = new WeakReference<>(activity);
        Intent intent = activity.getIntent();
        if (intent != null && (intent.getFlags() & Intent.FLAG_ACTIVITY_NEW_DOCUMENT) != 0) {
            documentTaskIds.add(activity.getTaskId());
        }
    }

    private boolean isInDocumentWindow(Activity activity) {
        if (activity == null) return false;
        if (documentTaskIds.contains(activity.getTaskId())) return true;
        Intent intent = activity.getIntent();
        return intent != null && (intent.getFlags() & Intent.FLAG_ACTIVITY_NEW_DOCUMENT) != 0;
    }
}
