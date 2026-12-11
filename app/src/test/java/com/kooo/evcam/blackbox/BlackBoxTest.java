package com.kooo.evcam.blackbox;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 黑匣子导出时的截断。
 *
 * <p>这份时间线是用来推断「系统到底听没听我们的」的，所以<b>不能从半行开始</b> ——
 * 半行会让人把两条记录读成一条，而报告里最不该出现的就是「看起来像真的」的假象。</p>
 */
public class BlackBoxTest {

    private static final String LOG =
            "09-20 10:00:00  进程启动\n"
                    + "09-20 10:00:01  服务 onCreate\n"
                    + "09-20 10:01:00  心跳\n"
                    + "09-20 10:02:00  心跳\n";

    /** 刚轮换过：上一份接在前面，时间线不断。 */
    @Test
    public void theRotatedFileComesFirst() {
        assertEquals("a\nb\n", BlackBox.joined("a\n", "b\n"));
        assertEquals("上一份没以换行结尾也不能把两条粘成一行",
                "a\nb\n", BlackBox.joined("a", "b\n"));
        assertEquals("b\n", BlackBox.joined("", "b\n"));
        assertEquals("a\n", BlackBox.joined("a\n", ""));
    }

    @Test
    public void shortLogComesBackWhole() {
        assertEquals(LOG, BlackBox.tail(LOG, 10_000));
    }

    @Test
    public void keepsOnlyWholeLinesFromTheEnd() {
        String cut = BlackBox.tail(LOG, 40);
        assertTrue("要带一句说明，免得看的人以为这就是全部", cut.startsWith("…"));
        for (String line : cut.split("\n")) {
            assertTrue("每一行要么是说明，要么是完整的一条记录: " + line,
                    line.startsWith("…") || line.startsWith("09-20 "));
        }
        assertTrue("留下的该是最后那几条", cut.endsWith("10:02:00  心跳\n"));
    }

    /** 整个文件就一行（还没换行）时不能崩，也不能返回空。 */
    @Test
    public void survivesOneHugeLine() {
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            huge.append("0123456789");
        }
        String cut = BlackBox.tail(huge.toString(), 50);
        assertTrue(cut.startsWith("…"));
        assertTrue(cut.length() > 50);
    }

    @Test
    public void handlesNothing() {
        assertEquals("", BlackBox.tail(null, 100));
        assertEquals("abc", BlackBox.tail("abc", 0));
    }

    /** 广播 action 在汇总行里只写短名，否则一行放不下几个。 */
    @Test
    public void shortensBroadcastActions() {
        assertEquals("SCREEN_ON", BlackBox.shortAction("android.intent.action.SCREEN_ON"));
        assertEquals("ACTION_KEEP_ALIVE", BlackBox.shortAction("com.kooo.evcam.ACTION_KEEP_ALIVE"));
        assertEquals("plain", BlackBox.shortAction("plain"));
        assertEquals("null", BlackBox.shortAction(null));
    }

    // ---------------------------------------------------------------- U 盘那一份（取自 dts88 4.7.0-alpha）

    /** 报告里已经列出的第一条记录，是 U 盘那一份里「更早」的分界。 */
    @Test
    public void usbCopyKeepsOnlyWhatIsOlderThanTheReport() {
        String usb = "09-19 08:00:00  进程启动\n" + LOG;
        assertEquals("09-19 08:00:00  进程启动\n", BlackBox.olderPart(usb, LOG));
    }

    @Test
    public void nothingOlderWhenTheReportStartsWhereTheUsbCopyStarts() {
        assertEquals("", BlackBox.olderPart(LOG, LOG));
    }

    /** 报告前面的「…」说明不算记录；对不上时是 null，不能把整段 U 盘那份当成「更早」。 */
    @Test
    public void ignoresTheCutNoteAndNeverGuesses() {
        String shown = "…（前面还有 3 行没列出）\n" + LOG;
        assertEquals("09-20 10:00:00  进程启动", BlackBox.firstRecord(shown));
        assertEquals(null, BlackBox.olderPart("09-18 00:00:00  别的\n", shown));
        assertEquals(null, BlackBox.firstRecord(""));
        assertEquals(null, BlackBox.olderPart(LOG, ""));
    }

    /** 只认整行：第一条恰好是 U 盘那一份某一行的后半截时，不算对上。 */
    @Test
    public void matchesWholeLinesOnly() {
        String usb = "X 09-20 10:00:00  进程启动\n09-20 10:02:00  心跳\n";
        assertEquals(null, BlackBox.olderPart(usb, "09-20 10:00:00  进程启动\n"));
    }
}
