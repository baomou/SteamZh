package com.steamzh;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 一个页面目标的翻译会话，跑在自己的线程里：
 *   连接 -> 注入脚本 -> 取出待翻译文本 -> 并发翻译 -> 写回页面。
 *
 * 每个页面独立线程，互不阻塞：一个页面在等翻译结果时，
 * 新打开的页面也能立刻被发现并开始处理。
 */
public class Session implements Runnable {

    /** 每轮最多处理的条数 */
    private static final int BATCH = 20;
    /** 每翻完这么多条就立刻写回页面，让用户尽早看到变化 */
    private static final int CHUNK = 4;

    private final Target target;
    private final BingTranslator translator;

    private volatile boolean running = true;
    private CdpClient cdp;
    private boolean installed;
    private int translatedCount;
    private int connectFailures;
    private boolean lastShowSource = Config.showSource;
    private Thread thread;

    public Session(Target target, BingTranslator translator) {
        this.target = target;
        this.translator = translator;
    }

    public void start() {
        thread = new Thread(this, "steamzh-" + target.id);
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        running = false;
        if (cdp != null) {
            try {
                cdp.close();
            } catch (Exception ignored) {
            }
            cdp = null;
        }
    }

    @Override
    public void run() {
        while (running) {
            try {
                tick();
                connectFailures = 0;
            } catch (Exception e) {
                connectFailures++;
                Log.debug("[页面] " + target.describe() + " 异常: " + e.getMessage());
                // 连接可能已经失效，丢弃后重连
                if (cdp != null) {
                    try {
                        cdp.close();
                    } catch (Exception ignored) {
                    }
                    cdp = null;
                }
                installed = false;
                if (connectFailures > 30) {
                    Log.warn("[页面] " + target.describe() + " 连续失败，放弃");
                    return;
                }
                sleep(1000);
            }
            sleep(300);
        }
    }

    private void tick() throws Exception {
        if (cdp == null) {
            cdp = CdpClient.connect(target.wsUrl);
            Log.debug("[连接] " + target.describe());

            call("window.__stzh = undefined");
            call(PageScript.INIT);
            installed = true;
            Log.debug("[注入] " + target.describe());
        }

        // 设置里改了「悬停显示原文」就同步给页面
        if (lastShowSource != Config.showSource) {
            call("window.__stzh.setShowSource(" + Config.showSource + ")");
            lastShowSource = Config.showSource;
        }

        String drainedResp = call("window.__stzh ? window.__stzh.drain(" + BATCH + ") : 'NO_SCRIPT'");
        String drainedJson = JsonUtil.extractString(drainedResp, "value");

        // 页面导航后脚本会丢，补注入
        if ("NO_SCRIPT".equals(drainedJson)) {
            call(PageScript.INIT);
            return;
        }
        if (drainedJson == null || drainedJson.isEmpty() || drainedJson.equals("[]")) {
            return;
        }

        List<Long> ids = new ArrayList<>();
        List<String> texts = new ArrayList<>();
        Matcher m = Pattern.compile("\"id\":(\\d+),\"text\":\"((?:[^\"\\\\]|\\\\.)*)\"")
                .matcher(drainedJson);
        while (m.find()) {
            ids.add(Long.parseLong(m.group(1)));
            texts.add(JsonUtil.unescape(m.group(2)));
        }
        if (ids.isEmpty()) return;

        // 分批翻译、分批写回：每 CHUNK 条落地一次，页面会逐步变成中文，
        // 而不是等全部翻完才一次性刷新。
        for (int start = 0; start < ids.size(); start += CHUNK) {
            int end = Math.min(start + CHUNK, ids.size());
            List<Long> idPart = ids.subList(start, end);
            List<String> textPart = texts.subList(start, end);

            List<String> results = translator.translateMany(textPart);
            applyBatch(idPart, results);
        }
    }

    /** 把一批译文写回页面 */
    private void applyBatch(List<Long> ids, List<String> results) throws Exception {
        StringBuilder applied = new StringBuilder("[");
        int okCount = 0;
        for (int i = 0; i < ids.size(); i++) {
            String tr = results.get(i);
            if (applied.length() > 1) applied.append(',');
            applied.append("{\"id\":").append(ids.get(i))
                    .append(",\"translated\":")
                    .append(tr == null ? "null" : JsonUtil.escape(tr))
                    .append('}');
            if (tr != null) okCount++;
        }
        applied.append(']');

        call("window.__stzh.apply(" + JsonUtil.escape(applied.toString()) + ")");

        translatedCount += okCount;
        if (okCount > 0) {
            Log.debug("[翻译] " + target.describe()
                    + " 本轮 " + okCount + " 条，累计 " + translatedCount);
        }
    }

    /** 在页面里执行一段 JS，返回完整的 CDP 响应 */
    private String call(String expression) throws Exception {
        String params = "{\"expression\":" + JsonUtil.escape(expression)
                + ",\"returnByValue\":true,\"awaitPromise\":false}";
        return cdp.send("Runtime.evaluate", params);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    public String id() {
        return target.id;
    }
}
