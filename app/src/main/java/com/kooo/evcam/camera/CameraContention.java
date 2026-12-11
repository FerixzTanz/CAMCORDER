package com.kooo.evcam.camera;

import android.app.ActivityManager;
import android.content.Context;
import android.os.SystemClock;

import com.kooo.evcam.MainActivity;
import com.kooo.evcam.blackbox.BlackBox;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 相机争用的调试日志：谁在什么时候拿了哪一路、我们哪一路紧跟着被断开、我们重开之后谁被顶掉。
 *
 * <p>项目所有者 2026-09-27：车机原生的后座画面逻辑上不该和环视冲突，先照常拿相机，
 * 用日志把过程记清楚。这里只记，不改任何行为。每一行都带上我们当时的处境：
 * 进程重要性（相机服务按它排优先级）、主界面在不在前台、我们开着哪几路。</p>
 *
 * <p>要回答的问题：车机的座舱画面拿相机 1 时，我们的相机 2 是不是紧跟着被断开（两路在相机服务里冲突）；
 * 我们重开相机 2 之后，相机 1 是不是马上空出来（我们把原厂画面顶掉了）；
 * 以及这两件事跟主界面在不在前台有没有关系。</p>
 *
 * <p>一路不可用、不是我们时，那一刻查一下相机列表（{@link CameraAvailabilityWatch#listed}），列表里没有它就写「从相机列表消失」、
 * 回来时写「回到相机列表」，不写成别的程序拿了 —— 安卓对两种发的是同一声，离车后约 98 秒后座舱那一下多半是断电或被系统锁住
 * （取自 dts88 4.7.1-alpha）。</p>
 */
public final class CameraContention {

    /** 两件事隔多久以内算「紧跟着」。 */
    private static final long LINK_MS = 5_000L;

    private static final Map<String, Long> OTHERS_TOOK_AT = new ConcurrentHashMap<>();
    /** 表上那几路里，不可用的那一刻已经不在相机列表里的。只影响这里的说法。 */
    private static final Set<String> VANISHED = ConcurrentHashMap.newKeySet();
    private static volatile String lastOthersId = "";
    private static volatile long lastOthersAt;
    private static volatile String lastOurOpenId = "";
    private static volatile long lastOurOpenAt;

    private CameraContention() {
    }

    /**
     * 相机服务报：这一路不可用，不是我们开的。
     *
     * @param vanished 那一刻它已经不在相机列表里（{@link CameraAvailabilityWatch#listed}）：不是别的程序拿了
     */
    static void othersTook(String cameraId, boolean vanished) {
        long now = SystemClock.elapsedRealtime();
        OTHERS_TOOK_AT.put(cameraId, now);
        if (vanished) {
            VANISHED.add(cameraId);
        } else {
            VANISHED.remove(cameraId);
        }
        lastOthersId = cameraId;
        lastOthersAt = now;
        BlackBox.noteImportant(vanished
                ? "争用：相机 " + cameraId + " 从相机列表消失了（不是别的程序拿了）；我们此刻 " + describeUs()
                : "争用：别的程序拿了相机 " + cameraId + "；我们此刻 " + describeUs());
    }

    /** 相机服务报：这一路空出来了。 */
    static void othersReleased(String cameraId) {
        Long took = OTHERS_TOOK_AT.remove(cameraId);
        if (took == null) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (VANISHED.remove(cameraId)) {
            BlackBox.noteImportant("争用：相机 " + cameraId + " 回到相机列表，消失了 " + (now - took) + " ms");
            return;
        }
        long sinceOurOpen = lastOurOpenAt == 0 ? -1 : now - lastOurOpenAt;
        BlackBox.noteImportant("争用：相机 " + cameraId + " 空出来了，别的程序拿了 " + (now - took) + " ms"
                + (sinceOurOpen >= 0 && sinceOurOpen < LINK_MS
                        ? "；距我们重开相机 " + lastOurOpenId + " 才 " + sinceOurOpen + " ms —— 多半是被我们顶掉的" : ""));
    }

    /** 我们的一路被相机服务断开了（onDisconnected）。 */
    public static void ourCameraDisconnected(String cameraId) {
        long since = lastOthersAt == 0 ? -1 : SystemClock.elapsedRealtime() - lastOthersAt;
        BlackBox.noteImportant("争用：我们的相机 " + cameraId + " 被断开"
                + (since >= 0 && since < LINK_MS
                        ? "，距别的程序拿相机 " + lastOthersId + " 才 " + since + " ms —— 两路在相机服务里冲突" : "")
                + "；我们此刻 " + describeUs());
    }

    /** 我们打开（或重开）成功了。别的程序还占着相机时才值一行。 */
    public static void ourCameraOpened(String cameraId, int attempt) {
        lastOurOpenId = cameraId;
        lastOurOpenAt = SystemClock.elapsedRealtime();
        if (!OTHERS_TOOK_AT.isEmpty()) {
            BlackBox.noteImportant("争用：别的程序占着相机 " + OTHERS_TOOK_AT.keySet() + "，我们开相机 " + cameraId
                    + " 成功（第 " + attempt + " 次重连）；我们此刻 " + describeUs());
        }
    }

    /** 我们打开失败了。别的程序占着相机时才值一行。 */
    public static void ourOpenFailed(String cameraId, String error) {
        if (!OTHERS_TOOK_AT.isEmpty()) {
            BlackBox.noteImportant("争用：我们开相机 " + cameraId + " 失败：" + error + "；别的程序占着 "
                    + OTHERS_TOOK_AT.keySet() + "；我们此刻 " + describeUs());
        }
    }

    /** 相机服务说访问优先级变了（前后台切换那种）。 */
    static void prioritiesChanged() {
        BlackBox.noteImportant("相机服务：访问优先级变了；我们此刻 " + describeUs());
    }

    /** 我们此刻的处境，ASCII 一行：importance=… main=… open=[…]。 */
    public static String describeUs() {
        StringBuilder sb = new StringBuilder();
        try {
            ActivityManager.RunningAppProcessInfo info = new ActivityManager.RunningAppProcessInfo();
            ActivityManager.getMyMemoryState(info);
            sb.append("importance=").append(info.importance);
        } catch (Throwable t) {
            sb.append("importance=?");
        }
        sb.append(" main=").append(MainActivity.getInstance() == null ? "none"
                : (StallWatch.isForeground() ? "foreground" : "background"));
        try {
            MultiCameraManager manager = CameraManagerHolder.getInstance().getCameraManager();
            StringBuilder open = new StringBuilder();
            if (manager != null) {
                for (String key : new String[]{CameraSlots.KEY_SURROUND, CameraSlots.KEY_CABIN_FRONT,
                        CameraSlots.KEY_CABIN_REAR, CameraSlots.KEY_FOURTH}) {
                    SingleCamera camera = manager.getCamera(key);
                    if (camera != null && camera.holdsOrIsOpening()) {
                        open.append(open.length() > 0 ? "," : "").append(camera.getCameraId());
                    }
                }
            }
            sb.append(" open=[").append(open).append("]");
        } catch (Throwable t) {
            sb.append(" open=?");
        }
        return sb.toString();
    }
}
