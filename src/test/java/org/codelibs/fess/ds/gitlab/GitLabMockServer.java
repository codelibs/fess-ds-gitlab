/*
 * Copyright 2012-2025 CodeLibs Project and the Others.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language
 * governing permissions and limitations under the License.
 */
package org.codelibs.fess.ds.gitlab;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.sun.net.httpserver.HttpServer;

/**
 * A local HTTP server standing in for the GitLab REST API, answering with the shapes of its documentation.
 * A route is a path below {@code /api/v4}, plus {@code ?page=N} or {@code ?page_token=X} for a later page.
 * Each route answers its queued responses in order and repeats the last one.
 */
public class GitLabMockServer {

    /** One canned response. */
    public record Response(int status, String body, Map<String, String> headers) {
    }

    /** One received request. */
    public record Request(String path, String query, String token) {
    }

    private final Map<String, Deque<Response>> routes = new HashMap<>();

    private final List<Request> requests = new ArrayList<>();

    private HttpServer server;

    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            final String raw = exchange.getRequestURI().getRawPath();
            final String path = raw.startsWith("/api/v4") ? raw.substring("/api/v4".length()) : raw;
            final String query = exchange.getRequestURI().getRawQuery();
            final Response response;
            synchronized (this) {
                requests.add(new Request(path, query, exchange.getRequestHeaders().getFirst("PRIVATE-TOKEN")));
                String key = path;
                if (query != null) {
                    for (final String param : query.split("&")) {
                        if (param.startsWith("page_token=") || param.startsWith("page=") && !"page=1".equals(param)) {
                            key = path + "?" + param;
                        }
                    }
                }
                final Deque<Response> queue = routes.get(key);
                if (queue == null) {
                    response = new Response(404, "", Map.of());
                } else {
                    response = queue.size() > 1 ? queue.poll() : queue.peek();
                }
            }
            response.headers().forEach((k, v) -> exchange.getResponseHeaders().add(k, v));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            final byte[] bytes = response.body().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(response.status(), bytes.length == 0 ? -1 : bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
    }

    public void stop() {
        server.stop(0);
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Replaces the responses of a route. */
    public synchronized void on(final String route, final Response... responses) {
        routes.put(route, new ArrayDeque<>(Arrays.asList(responses)));
    }

    /** A single resource, or a listing which is not paged by number. */
    public void json(final String route, final String body) {
        on(route, ok(body));
    }

    /** A listing of one page. */
    public void list(final String route, final String... items) {
        on(route, page(1, 0, items));
    }

    public static Response ok(final String body) {
        return new Response(200, body, Map.of());
    }

    /** A page of a listing; {@code next} 0 means that it is the last one. */
    public static Response page(final int page, final int next, final String... items) {
        final Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Page", String.valueOf(page));
        headers.put("X-Next-Page", next == 0 ? "" : String.valueOf(next));
        headers.put("X-Per-Page", "100");
        return new Response(200, array(items), headers);
    }

    public static Response status(final int status, final Map<String, String> headers) {
        return new Response(status, "", headers);
    }

    public synchronized List<Request> requests() {
        return new ArrayList<>(requests);
    }

    public int count(final String path) {
        return (int) requests().stream().filter(r -> r.path().equals(path)).count();
    }

    // ===== GitLab shaped JSON =====

    public static String array(final String... items) {
        return "[" + String.join(",", items) + "]";
    }

    /** A project with every feature enabled. */
    public static String project(final int id, final String path, final String visibility) {
        return "{\"id\":" + id + ",\"path_with_namespace\":\"" + path + "\",\"visibility\":\"" + visibility
                + "\",\"web_url\":\"https://gitlab.example.com/" + path + "\",\"default_branch\":\"main\",\"empty_repo\":false,"
                + "\"issues_access_level\":\"enabled\",\"merge_requests_access_level\":\"enabled\","
                + "\"repository_access_level\":\"enabled\",\"wiki_access_level\":\"enabled\",\"open_issues_count\":0}";
    }

    /** Changes one string field of a JSON object made by this class; {@code null} removes it. */
    public static String with(final String json, final String field, final String value) {
        final String removed = json.replaceFirst("\"" + field + "\":(\"[^\"]*\"|true|false|null|\\d+),?", "").replaceFirst(",}$", "}");
        return value == null ? removed : removed.substring(0, removed.length() - 1) + ",\"" + field + "\":" + value + "}";
    }

    public static String member(final int id, final String username, final int accessLevel) {
        return "{\"id\":" + id + ",\"username\":\"" + username + "\",\"name\":\"n\",\"state\":\"active\",\"locked\":false,"
                + "\"access_level\":" + accessLevel + ",\"expires_at\":null}";
    }

    public static String user(final int id, final String username) {
        return "{\"id\":" + id + ",\"username\":\"" + username + "\",\"name\":\"n\",\"state\":\"active\"}";
    }

    public static String adminUser(final int id, final String username) {
        return "{\"id\":" + id + ",\"username\":\"" + username + "\",\"email\":\"" + username + "@Example.com\",\"state\":\"active\","
                + "\"external\":false,\"confirmed_at\":\"2026-01-01T00:00:00.000Z\"}";
    }

    public static String author(final String username, final String state) {
        return "{\"id\":1,\"username\":\"" + username + "\",\"name\":\"n\",\"state\":\"" + state + "\"}";
    }

    public static String issue(final int iid) {
        return "{\"id\":" + (1000 + iid) + ",\"iid\":" + iid + ",\"title\":\"issue " + iid + "\",\"description\":\"description " + iid
                + "\",\"state\":\"opened\",\"confidential\":false,\"issue_type\":\"issue\",\"labels\":[\"bug\"],"
                + "\"web_url\":\"https://gitlab.example.com/group/app/-/issues/" + iid + "\",\"created_at\":\"2026-01-01T00:00:00.000Z\","
                + "\"updated_at\":\"2026-01-02T00:00:00.000Z\",\"author\":" + author("root", "active") + "}";
    }

    public static String mergeRequest(final int iid) {
        return "{\"id\":" + (2000 + iid) + ",\"iid\":" + iid + ",\"title\":\"mr " + iid + "\",\"description\":\"change " + iid
                + "\",\"state\":\"merged\",\"labels\":[],\"web_url\":\"https://gitlab.example.com/group/app/-/merge_requests/" + iid
                + "\",\"created_at\":\"2026-01-01T00:00:00.000Z\",\"updated_at\":\"2026-01-02T00:00:00.000Z\",\"author\":"
                + author("root", "active") + "}";
    }

    public static String note(final String body) {
        return "{\"id\":1,\"body\":\"" + body + "\",\"system\":false,\"confidential\":false,\"internal\":false,\"author\":"
                + author("root", "active") + "}";
    }

    public static String entry(final String type, final String mode, final String path, final String sha) {
        return "{\"id\":\"" + sha + "\",\"name\":\"" + path.substring(path.lastIndexOf('/') + 1) + "\",\"type\":\"" + type
                + "\",\"path\":\"" + path + "\",\"mode\":\"" + mode + "\"}";
    }

    public static String file(final String path, final String sha) {
        return entry("blob", "100644", path, sha);
    }

    public static String wikiPage(final String slug, final String content) {
        return "{\"slug\":\"" + slug + "\",\"title\":\"" + slug + "\",\"format\":\"markdown\",\"content\":\"" + content + "\"}";
    }
}
