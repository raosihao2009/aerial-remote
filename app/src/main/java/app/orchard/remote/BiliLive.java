package app.orchard.remote;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 手机端直拉直播流的取流解析层(与电视端 BiliLiveApi / 预览解析同口径, 精简移植)。
 * 全部走网络, 只能在后台线程调用。
 *
 * 根治方案: 壳只做无 CORS 限制的解析, 解码与显示全部放回网页内嵌 video + hls.js / flv.js。
 * 因此这里只产出网页可播的候选:
 *   - HLS(m3u8 / fmp4 分片): 交 hls.js 播放, avc(H.264) 优先, hevc 兜底;
 *   - FLV(http_stream, AVC): 交网页 flv.js 经 MSE 播放; FLV 内 HEVC flv.js 解不了, 丢弃;
 *   - 非 B 站直链 mp4/mov: 交网页 video.src 直接播。
 * 未开播或解析失败返回空列表。
 */
final class BiliLive {
    private BiliLive() {}

    static final class WebCand {
        final String url;
        /** "hls" 交 hls.js; "flv" 交 flv.js; "direct" 交 video.src 直链。 */
        final String kind;
        /** "avc" / "hevc" / ""。 */
        final String codec;
        WebCand(String url, String kind, String codec) {
            this.url = url;
            this.kind = kind;
            this.codec = codec;
        }
    }

    private static final String UA = "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";
    private static final Pattern ROOM = Pattern.compile("live\\.bilibili\\.com/(\\d+)");
    private static String buvid3;

    /** 是不是 B 站来源(含 b23.tv / bili2233.cn 等短链域名)。 */
    static boolean isBili(String url) {
        if (url == null) return false;
        String h = url.toLowerCase();
        return h.contains("bilibili.com") || h.contains("b23.tv")
                || h.contains("bili2233.cn") || h.contains("bili23.cn");
    }

    private static synchronized String buvid3() {
        if (buvid3 != null) return buvid3;
        String b3 = "buvid3_placeholder";
        try {
            HttpURLConnection c = (HttpURLConnection) new URL("https://api.bilibili.com/x/frontend/finger/spi").openConnection();
            c.setRequestProperty("User-Agent", UA);
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            JSONObject body = new JSONObject(read(c));
            b3 = body.getJSONObject("data").getString("b_3");
            c.disconnect();
        } catch (Exception e) {
            // 拿不到匿名 buvid3 就用占位串, 访客档仍能请求。
        }
        buvid3 = b3;
        return buvid3;
    }

    private static String cookieHeader() {
        return "buvid3=" + buvid3();
    }

    /** 解析出网页可播的有序候选; 无可播内容返回空列表。 */
    static List<WebCand> resolveWeb(String sourceUrl) {
        List<WebCand> out = new ArrayList<>();
        if (sourceUrl == null || sourceUrl.trim().isEmpty()) return out;
        String url = sourceUrl.trim();
        String low = url.toLowerCase();
        if (low.endsWith(".m3u8")) {
            out.add(new WebCand(url, "hls", "avc"));
            return out;
        }
        if (!isBili(url)) {
            // 非 B 站: mp4/mov 直链可直接喂 video; 其余格式网页暂不支持。
            if (low.endsWith(".mp4") || low.endsWith(".mov") || low.endsWith(".m4v")) {
                out.add(new WebCand(url, "direct", "avc"));
            }
            return out;
        }
        Long room = extractRoomId(url);
        if (room == null) return out;
        JSONObject data = playInfo(room, 0);
        if (data == null) return out;
        if (data.optInt("live_status", 1) != 1) return out; // 未开播
        List<WebCand> avc = new ArrayList<>();
        List<WebCand> hevc = new ArrayList<>();
        try {
            JSONArray streams = data.getJSONObject("playurl_info").getJSONObject("playurl").getJSONArray("stream");
            for (int i = 0; i < streams.length(); i++) {
                JSONObject s = streams.getJSONObject(i);
                String protocol = s.optString("protocol_name", "");
                boolean isDirect = protocol.equals("http_stream");
                boolean isHls = protocol.equals("http_hls");
                if (!isDirect && !isHls) continue; // 只收直连 FLV 与 HLS, 其它协议丢弃
                JSONArray fmts = s.getJSONArray("format");
                for (int j = 0; j < fmts.length(); j++) {
                    JSONObject f = fmts.getJSONObject(j);
                    if (isHls && !"ts".equals(f.optString("format_name", ""))) continue;
                    JSONArray codecs = f.getJSONArray("codec");
                    for (int k = 0; k < codecs.length(); k++) {
                        JSONObject codec = codecs.getJSONObject(k);
                        String name = codec.optString("codec_name", "avc");
                        boolean isHevc = "hevc".equals(name);
                        // FLV 内 HEVC: flv.js 解封装支持差, 丢弃; HEVC 只保留 HLS 兜底。
                        if (isDirect && isHevc) continue;
                        JSONArray uiArr = codec.getJSONArray("url_info");
                        String base = codec.getString("base_url");
                        String kind = isDirect ? "flv" : "hls";
                        for (int u = 0; u < uiArr.length(); u++) {
                            JSONObject ui = uiArr.getJSONObject(u);
                            String full = ui.getString("host") + base + ui.getString("extra");
                            WebCand cand = new WebCand(full, kind, name);
                            (isHevc ? hevc : avc).add(cand);
                        }
                    }
                }
            }
        } catch (Exception e) {
            return out;
        }
        // avc 优先, hevc 兜底; 同组保持接口返回序。
        out.addAll(avc);
        out.addAll(hevc);
        return out;
    }

    private static JSONObject playInfo(long roomId, int qn) {
        try {
            String api = "https://api.live.bilibili.com/xlive/web-room/v2/index/getRoomPlayInfo?room_id=" + roomId
                    + "&protocol=0,1&format=0,1,2&codec=0,1&qn=" + qn + "&platform=web";
            HttpURLConnection c = (HttpURLConnection) new URL(api).openConnection();
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Referer", "https://live.bilibili.com/");
            c.setRequestProperty("Cookie", cookieHeader());
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            JSONObject body = new JSONObject(read(c));
            c.disconnect();
            return body.optJSONObject("data");
        } catch (Exception e) {
            return null;
        }
    }

    private static Long extractRoomId(String url) {
        Long r = matchRoom(url);
        if (r != null) return r;
        String loc = url;
        for (int hops = 0; hops < 4 && loc != null && !loc.isEmpty(); hops++) {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(loc).openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                loc = c.getHeaderField("Location");
                c.disconnect();
                r = matchRoom(loc);
                if (r != null) return r;
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    private static Long matchRoom(String url) {
        if (url == null) return null;
        Matcher m = ROOM.matcher(url);
        if (m.find()) {
            try { return Long.parseLong(m.group(1)); } catch (Exception ignored) {}
        }
        return null;
    }

    private static String read(HttpURLConnection c) throws Exception {
        InputStream in = c.getInputStream();
        BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = br.readLine()) != null) sb.append(line);
        br.close();
        return sb.toString();
    }
}
