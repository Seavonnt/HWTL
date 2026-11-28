// SPDX-FileCopyrightText: Copyright (C) 2026 ThunderLauncher Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.wt;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/// Client for the War Thunder Live community site.
///
/// Feeds are public: the skin and sight lists can be read and downloaded without logging in.
/// Each entry already carries its download link, so installing is a single request.
@NotNullByDefault
public final class WtLiveClient {

    /// Feed endpoint for regular (public) content.
    private static final String FEED_URL = "https://live.warthunder.com/api/feed/get_regular/";

    /// Base of the site, used for referer and downloads.
    private static final String SITE = "https://live.warthunder.com";

    /// One community item.
    ///
    /// @param title      display name
    /// @param author     author nickname
    /// @param fileName   archive name as published
    /// @param download   direct download link
    /// @param preview    preview image link, may be `null`
    /// @param downloads  download count
    public record Item(String title, String author, String fileName,
                       String download, @Nullable String preview, int downloads) {
    }

    private final HttpClient client = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    /// Searches the public feed.
    ///
    /// @param content one of `camouflage`, `sight`, `sound`
    /// @param query   search text; the site only matches tags, so a bare word finds nothing
    /// @param page    zero-based page
    /// @return matching items, possibly empty
    /// @throws IOException when the site cannot be reached
    public List<Item> search(String content, @Nullable String query, int page) throws IOException {
        // 非官方构建：WTLive 接口已移除。
        if (Boolean.TRUE) {
            throw new IOException("当前为非官方构建版本，已移除 WTLive 的 API 密钥");
        }
        StringBuilder body = new StringBuilder()
                .append("content=").append(URLEncoder.encode(content, StandardCharsets.UTF_8))
                .append("&sort=rating&page=").append(page)
                .append("&subtype=all&additional=%7B%7D");
        if (query != null && !query.isBlank()) {
            body.append("&searchString=").append(
                    URLEncoder.encode(query.startsWith("#") ? query : "#" + query,
                            StandardCharsets.UTF_8));
        }

        HttpRequest request = HttpRequest.newBuilder(URI.create(FEED_URL))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Referer", SITE + "/feed/camouflages/")
                .header("User-Agent", "Mozilla/5.0 HWTL")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("请求被中断", e);
        }
        if (response.statusCode() / 100 != 2) {
            throw new IOException("社区接口返回 HTTP " + response.statusCode());
        }
        return parse(response.body());
    }

    /// Parses the feed response.
    ///
    /// @param json raw response body
    /// @return items in response order
    static List<Item> parse(String json) throws IOException {
        Object root = Json.parse(json);
        if (!(root instanceof Map<?, ?> map)) {
            throw new IOException("社区接口返回了非对象内容");
        }
        if (!"OK".equals(map.get("status"))) {
            return List.of();
        }
        if (!(map.get("data") instanceof Map<?, ?> data)
                || !(data.get("list") instanceof List<?> list)) {
            return List.of();
        }

        List<Item> items = new ArrayList<>();
        for (Object raw : list) {
            if (!(raw instanceof Map<?, ?> entry)) {
                continue;
            }
            String author = "";
            if (entry.get("author") instanceof Map<?, ?> a && a.get("nickname") instanceof String n) {
                author = n;
            }
            String fileName = "";
            String link = "";
            if (entry.get("file") instanceof Map<?, ?> f) {
                if (f.get("name") instanceof String n) {
                    fileName = n;
                }
                if (f.get("link") instanceof String l) {
                    link = l;
                }
            }
            String preview = null;
            if (entry.get("images") instanceof List<?> images && !images.isEmpty()
                    && images.get(0) instanceof Map<?, ?> image
                    && image.get("src") instanceof String src) {
                preview = src;
            }
            if (link.isEmpty()) {
                continue;
            }
            String title = fileName.isEmpty() ? ("作品 " + entry.get("id")) : fileName;
            int downloads = entry.get("downloads") instanceof Number n ? n.intValue() : 0;
            items.add(new Item(title, author, fileName, link, preview, downloads));
        }
        return items;
    }

    /// Minimal JSON reader; the feed is simple enough that a dependency would be overkill.
    @NotNullByDefault
    private static final class Json {

        private final String text;
        private int position;

        private Json(String text) {
            this.text = text;
        }

        static Object parse(String text) throws IOException {
            Json parser = new Json(text);
            Object value = parser.read();
            parser.skipWhitespace();
            return value;
        }

        private Object read() throws IOException {
            skipWhitespace();
            if (position >= text.length()) {
                throw new IOException("JSON 意外结束");
            }
            char c = text.charAt(position);
            return switch (c) {
                case '{' -> object();
                case '[' -> array();
                case '"' -> string();
                case 't' -> literal("true", Boolean.TRUE);
                case 'f' -> literal("false", Boolean.FALSE);
                case 'n' -> literal("null", null);
                default -> number();
            };
        }

        private Map<String, Object> object() throws IOException {
            Map<String, Object> map = new LinkedHashMap<>();
            position++;
            skipWhitespace();
            if (peek() == '}') {
                position++;
                return map;
            }
            while (true) {
                skipWhitespace();
                String key = string();
                skipWhitespace();
                expect(':');
                map.put(key, read());
                skipWhitespace();
                char c = text.charAt(position++);
                if (c == '}') {
                    return map;
                }
                if (c != ',') {
                    throw new IOException("JSON 对象格式错误");
                }
            }
        }

        private List<Object> array() throws IOException {
            List<Object> list = new ArrayList<>();
            position++;
            skipWhitespace();
            if (peek() == ']') {
                position++;
                return list;
            }
            while (true) {
                list.add(read());
                skipWhitespace();
                char c = text.charAt(position++);
                if (c == ']') {
                    return list;
                }
                if (c != ',') {
                    throw new IOException("JSON 数组格式错误");
                }
            }
        }

        private String string() throws IOException {
            expect('"');
            StringBuilder out = new StringBuilder();
            while (true) {
                char c = text.charAt(position++);
                if (c == '"') {
                    return out.toString();
                }
                if (c != '\\') {
                    out.append(c);
                    continue;
                }
                char escaped = text.charAt(position++);
                switch (escaped) {
                    case 'n' -> out.append('\n');
                    case 'r' -> out.append('\r');
                    case 't' -> out.append('\t');
                    case 'b' -> out.append('\b');
                    case 'f' -> out.append('\f');
                    case 'u' -> {
                        out.append((char) Integer.parseInt(text.substring(position, position + 4), 16));
                        position += 4;
                    }
                    default -> out.append(escaped);
                }
            }
        }

        private Object number() throws IOException {
            int start = position;
            while (position < text.length()
                    && "-+.eE0123456789".indexOf(text.charAt(position)) >= 0) {
                position++;
            }
            String raw = text.substring(start, position);
            try {
                return raw.contains(".") || raw.contains("e") || raw.contains("E")
                        ? (Object) Double.parseDouble(raw)
                        : (Object) Long.parseLong(raw);
            } catch (NumberFormatException e) {
                throw new IOException("JSON 数字格式错误: " + raw);
            }
        }

        private Object literal(String word, Object value) throws IOException {
            if (!text.startsWith(word, position)) {
                throw new IOException("JSON 字面量错误");
            }
            position += word.length();
            return value;
        }

        private void expect(char c) throws IOException {
            skipWhitespace();
            if (peek() != c) {
                throw new IOException("JSON 期望 " + c);
            }
            position++;
        }

        private char peek() {
            return position < text.length() ? text.charAt(position) : '\0';
        }

        private void skipWhitespace() {
            while (position < text.length() && Character.isWhitespace(text.charAt(position))) {
                position++;
            }
        }
    }
}
