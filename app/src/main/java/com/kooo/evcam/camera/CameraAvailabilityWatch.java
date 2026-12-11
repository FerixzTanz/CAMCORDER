package com.kooo.evcam.camera;

import android.content.Context;
import android.hardware.camera2.CameraManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import androidx.annotation.NonNull;

import com.kooo.evcam.AppLog;
import com.kooo.evcam.blackbox.BlackBox;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 相机服务眼里，每一路相机此刻空不空 —— 和「我们自己开没开」对着看。
 *
 * <h3>为什么要这个</h3>
 *
 * <p>那种「环视打不开、座舱正常、重启应用和重装都没用、只有重启车机才好」的状态，
 * 到现在一次都没被日志抓到过：它发生的时候我们只知道「打不开」，不知道<b>是谁占着</b>。
 * 系统其实会告诉每个应用每一路相机什么时候被占用、什么时候空出来
 * （{@link CameraManager.AvailabilityCallback}），只是一直没人听。</p>
 *
 * <p>判据很直接：<b>相机服务说环视被占用，而我们自己没开它</b> —— 那就是别人拿着，
 * 或者是相机服务里一条没清掉的残留占用。后一种正是重启车机才能解开的那一类。
 * 注册的那一刻系统会把每一路当前的状态报一遍，所以卡死之后只要应用还能起来，
 * 黑匣子第一屏就能看到答案。</p>
 */
public final class CameraAvailabilityWatch {

    private static final String TAG = "CameraAvailability";

    /** 相机服务最近一次报的状态：true=空闲。 */
    private static final Map<String, Boolean> AVAILABLE = new ConcurrentHashMap<>();
    /** 那个状态从什么时候开始（开机起算，含深睡）。 */
    private static final Map<String, Long> SINCE = new ConcurrentHashMap<>();
    /** 那一刻是不是我们自己开着（或正在开）。 */
    private static final Map<String, Boolean> OURS = new ConcurrentHashMap<>();

    private static CameraManager.AvailabilityCallback callback;
    private static Context appContext;
    /** 查相机列表用（{@link #listed}）。{@link #start} 成功注册之后才有。 */
    private static volatile CameraManager cameraManager;

    private CameraAvailabilityWatch() {
    }

    /**
     * 进程一起就调：在后台线程上注册，立刻返回。
     *
     * <p>注册是进相机服务的 binder 调用，相机服务卡住时会卡好几秒；主线程不等相机服务
     * （zeekr-platform-notes §3.1.2），否则卡的就是整个应用的启动。</p>
     */
    public static void startAsync(Context context) {
        if (callback != null || context == null) {
            return;
        }
        final Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        Thread thread = new Thread(() -> start(app), "CameraAvailabilityWatch-init");
        thread.setDaemon(true);
        thread.start();
    }

    /** 开始听。重复调用无害。 */
    public static synchronized void start(Context context) {
        if (callback != null || context == null) {
            return;
        }
        CameraManager cm = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        if (cm == null) {
            return;
        }
        appContext = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        callback = new CameraManager.AvailabilityCallback() {
            @Override
            public void onCameraAccessPrioritiesChanged() {
                // 前后台切换时相机服务重排优先级（API 29+）：记一行；别的程序占着相机的话趁机试一次
                CameraContention.prioritiesChanged();
                CameraTaken.prioritiesChanged();
            }


            @Override
            public void onCameraAvailable(@NonNull String cameraId) {
                changed(cameraId, true);
            }

            @Override
            public void onCameraUnavailable(@NonNull String cameraId) {
                changed(cameraId, false);
            }
        };
        try {
            cm.registerAvailabilityCallback(callback, new Handler(Looper.getMainLooper()));
        } catch (Exception e) {
            // 容器里这条 binder 走不通的话，报告里会显示「没收到过」，不影响别的
            AppLog.w(TAG, "registerAvailabilityCallback failed: " + e);
            callback = null;
            return;
        }
        cameraManager = cm;
    }

    private static void changed(String cameraId, boolean available) {
        Boolean before = AVAILABLE.put(cameraId, available);
        if (before != null && before == available) {
            return;
        }
        boolean ours = weHoldOrOpen(cameraId);
        // 不是我们的「被占用」当场查一下相机列表：列表里没有它，就不是别的程序拿了（取自 dts88 4.7.1-alpha）
        boolean vanished = !available && !ours && !listed(cameraId);
        SINCE.put(cameraId, SystemClock.elapsedRealtime());
        OURS.put(cameraId, ours);
        // 别的程序拿走了相机：争用日志记一行；重开的节奏和接回由 CameraTaken 管
        if (available) {
            CameraContention.othersReleased(cameraId);
            CameraTaken.othersReleased(cameraId);
            // 不管之前是谁占着：这一路空了，看门狗停了手的话再救一轮
            MultiCameraManager manager = CameraManagerHolder.getInstance().getCameraManager();
            if (manager != null) {
                manager.liftStoppedRescue(cameraId);
            }
        } else if (!ours) {
            CameraContention.othersTook(cameraId, vanished);
            CameraTaken.othersTook(cameraId, appContext);
        }
        if (available) {
            // 我们开着它却说空闲：要么设备真被放掉了（10-07），要么是车机交接相机时的乱报（10-22 朋友的车、
            // dts88 10-10）。开录只信这一声两秒（StaleFreeReport），之后看画面
            BlackBox.noteImportant("相机服务: " + cameraId + " 空闲" + (before == null ? "（初始状态）" : "")
                    + (ours ? "（我们开着：真放掉了还是乱报，看之后两秒有没有画面）" : ""));
        } else {
            BlackBox.noteImportant("相机服务: " + cameraId + " 被占用"
                    + (ours ? "（我们开着）"
                    : vanished ? "（不是我们：它从相机列表消失了）"
                    : "（不是我们：别的程序，或相机服务里没清掉的占用）")
                    + (before == null ? "（初始状态）" : ""));
        }
    }

    /**
     * 这一路此刻在不在相机列表里（{@code CameraManager.getCameraIdList}）：读的是进程里的缓存，不开相机，和注册回调一样只是问。
     *
     * <p>相机服务对「被别的程序打开」和「从相机服务里没了」（NOT_PRESENT：断电、被系统收走）发的是同一声
     * {@code onCameraUnavailable}。没了的那一路先从缓存里拿掉、再发这一声（AOSP 12 {@code CameraManagerGlobal.onStatusChangedLocked}），
     * 所以收到时查一下就分得开：列表里没有它 = 从相机列表消失了。离车后约 98 秒后座舱相机 1 用不了，多半就是这种
     * （dts88 Lab 10-30：那一刻它从列表里消失，新起的进程也看不到），黑匣子以前一律写成「别的程序拿了」。</p>
     *
     * <p>还没开始听、或者查不成的，当它在：照旧的说法。只影响黑匣子和争用日志的说法，重开的节奏（{@link CameraTaken}）不变。</p>
     */
    static boolean listed(String cameraId) {
        CameraManager cm = cameraManager;
        if (cm == null || cameraId == null) {
            return true;
        }
        try {
            for (String id : cm.getCameraIdList()) {
                if (cameraId.equals(id)) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            AppLog.w(TAG, "getCameraIdList failed: " + e);
            return true;
        }
    }

    /** 这一路此刻是不是我们开着、或者正在开。 */
    static boolean weHoldOrOpen(String cameraId) {
        try {
            MultiCameraManager manager = CameraManagerHolder.getInstance().getCameraManager();
            if (manager == null) {
                return false;
            }
            for (String key : new String[]{CameraSlots.KEY_SURROUND, CameraSlots.KEY_CABIN_FRONT,
                    CameraSlots.KEY_CABIN_REAR, CameraSlots.KEY_FOURTH}) {
                SingleCamera camera = manager.getCamera(key);
                if (camera != null && cameraId.equals(camera.getCameraId())
                        && camera.holdsOrIsOpening()) {
                    return true;
                }
            }
        } catch (Exception e) {
            AppLog.w(TAG, "weHoldOrOpen: " + e);
        }
        return false;
    }

    /**
     * 相机服务最近一次报这一路「空闲」。我们以为开着、它却说空闲，说明我们手里那个设备已经被放掉了。
     * 没收到过回调（容器没转这条接口）就返回 false —— 不知道就不拦。
     */
    public static boolean reportedFree(String cameraId) {
        return cameraId != null && Boolean.TRUE.equals(AVAILABLE.get(cameraId));
    }

    /** 那一声「空闲」是多久以前报的（毫秒）；没报过空闲、或不知道什么时候报的，返回 -1。 */
    public static long reportedFreeForMs(String cameraId) {
        if (!reportedFree(cameraId)) {
            return -1;
        }
        Long since = SINCE.get(cameraId);
        return since == null ? -1 : SystemClock.elapsedRealtime() - since;
    }

    /** 有没有收到过回调。没有的话，多半是容器没把这条接口转过来。 */
    public static boolean heardAnything() {
        return !AVAILABLE.isEmpty();
    }

    /** 每一路：{空闲?, 持续多少毫秒, 当时是不是我们}，按相机编号排好。 */
    public static Map<String, long[]> snapshot() {
        Map<String, long[]> out = new TreeMap<>();
        long now = SystemClock.elapsedRealtime();
        for (Map.Entry<String, Boolean> e : AVAILABLE.entrySet()) {
            Long since = SINCE.get(e.getKey());
            Boolean ours = OURS.get(e.getKey());
            out.put(e.getKey(), new long[]{
                    e.getValue() ? 1 : 0,
                    since == null ? -1 : now - since,
                    ours != null && ours ? 1 : 0,
            });
        }
        return out;
    }
}
