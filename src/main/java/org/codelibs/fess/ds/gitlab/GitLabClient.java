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
import java.io.InputStream;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.codelibs.core.lang.StringUtil;
import org.codelibs.curl.Curl;
import org.codelibs.curl.CurlException;
import org.codelibs.curl.CurlRequest;
import org.codelibs.curl.CurlResponse;
import org.codelibs.fess.entity.DataStoreParams;
import org.codelibs.fess.exception.DataStoreException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * A client of the GitLab REST API: authentication with an access token, paging and retries. Every
 * failure is a {@link DataStoreException}.
 */
public class GitLabClient {

    /** The URL of GitLab, including the sub path if it has one. */
    protected static final String URL_PARAM = "url";
    /** The access token. Fess encrypts parameters whose name ends in "token". */
    protected static final String TOKEN_PARAM = "token";
    /** How often a failed request is repeated. */
    protected static final String MAX_RETRY_COUNT_PARAM = "max_retry_count";
    /** The connection timeout in milliseconds. */
    protected static final String CONNECTION_TIMEOUT_PARAM = "connection_timeout";
    /** The read timeout in milliseconds. */
    protected static final String READ_TIMEOUT_PARAM = "read_timeout";

    private static final int PAGE_SIZE = 100;

    private static final long MAX_RETRY_WAIT_MILLIS = 600_000L;

    private static final Pattern NEXT_LINK = Pattern.compile("<([^>]*)>\\s*;\\s*rel=\"next\"");

    private static final Pattern PAGE_TOKEN = Pattern.compile("[?&](page_token=[^&]*)");

    private static final ObjectMapper objectMapper = new ObjectMapper();

    private final String url;
    private final String token;
    private final int maxRetryCount;
    private final int connectionTimeout;
    private final int readTimeout;

    private BooleanSupplier alive = () -> true;

    /**
     * Creates a client from the data store parameters. No request is sent.
     *
     * @param paramMap the parameters
     */
    public GitLabClient(final DataStoreParams paramMap) {
        url = paramMap.getAsString(URL_PARAM, StringUtil.EMPTY).trim().replaceAll("/+$", "");
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw new DataStoreException(URL_PARAM + " must be the http or https URL of GitLab.");
        }
        token = paramMap.getAsString(TOKEN_PARAM, StringUtil.EMPTY).trim();
        if (token.isEmpty()) {
            throw new DataStoreException(TOKEN_PARAM + " is required.");
        }
        maxRetryCount = getNumber(paramMap, MAX_RETRY_COUNT_PARAM, 3);
        connectionTimeout = getNumber(paramMap, CONNECTION_TIMEOUT_PARAM, 10000);
        readTimeout = getNumber(paramMap, READ_TIMEOUT_PARAM, 30000);
    }

    /**
     * Sets the check which ends a wait when the crawl is stopped.
     *
     * @param alive returns {@code false} once the crawl is stopped
     */
    public void setAlive(final BooleanSupplier alive) {
        this.alive = alive;
    }

    /**
     * Returns the URL of GitLab.
     *
     * @return the URL without a trailing slash
     */
    public String getUrl() {
        return url;
    }

    /**
     * Gets one resource.
     *
     * @param path the path below {@code /api/v4}
     * @return the response
     */
    public JsonNode get(final String path) {
        return send(path, GitLabClient::readJson);
    }

    /**
     * Gets a file, unless it is too large.
     *
     * @param path the path below {@code /api/v4}
     * @param maxSize the largest size in bytes
     * @return the content, or {@code null} when it is larger
     */
    public byte[] getContent(final String path, final int maxSize) {
        return send(path, response -> {
            try (InputStream in = response.getContentAsStream()) {
                final byte[] content = in.readNBytes(maxSize + 1);
                return content.length > maxSize ? null : content;
            }
        });
    }

    /**
     * Reads every item of a listing which is paged by page numbers.
     *
     * @param path the path below {@code /api/v4}, with its query
     * @param consumer receives each item
     */
    public void forEach(final String path, final Consumer<JsonNode> consumer) {
        final String base = withPageSize(path);
        int page = 1;
        while (page > 0) {
            final int current = page;
            final Page result = send(base + "&page=" + current, response -> {
                final String number = response.getHeaderValue("x-page");
                // without it, a part of the listing could pass for the whole
                if (number == null) {
                    throw new GitLabApiException(0, "GitLab did not say which page of " + toName(path) + " it returned.", null);
                }
                return new Page(readJson(response), response.getHeaderValue("x-next-page"));
            });
            forEachItem(path, result.items(), consumer);
            final String next = result.next();
            if (StringUtil.isBlank(next)) {
                page = 0;
            } else if (next.matches("\\d{1,9}") && Integer.parseInt(next) > current) {
                page = Integer.parseInt(next);
            } else {
                throw new GitLabApiException(0, "GitLab returned an invalid next page for " + toName(path) + ".", null);
            }
        }
    }

    /**
     * Reads every item of a listing which is paged by keyset.
     *
     * @param path the path below {@code /api/v4}, with its query
     * @param consumer receives each item
     */
    public void forEachKeyset(final String path, final Consumer<JsonNode> consumer) {
        final String base = withPageSize(path) + "&pagination=keyset";
        String request = base;
        while (request != null) {
            final Page result = send(request, response -> new Page(readJson(response), response.getHeaderValue("link")));
            forEachItem(path, result.items(), consumer);
            request = null;
            final Matcher link = result.next() == null ? null : NEXT_LINK.matcher(result.next());
            if (link != null && link.find()) {
                // only the position is taken from the link, so the token never goes to another server
                final Matcher pageToken = PAGE_TOKEN.matcher(link.group(1));
                if (!pageToken.find()) {
                    throw new GitLabApiException(0, "GitLab returned an invalid next page for " + toName(path) + ".", null);
                }
                request = base + "&" + pageToken.group(1);
            }
        }
    }

    /** A page of a listing and where the next one is. */
    private record Page(JsonNode items, String next) {
    }

    /** Turns a successful response into its result. */
    private interface ResponseReader<T> {
        T read(CurlResponse response) throws IOException;
    }

    private <T> T send(final String path, final ResponseReader<T> reader) {
        int retries = 0;
        while (true) {
            final CurlRequest request = Curl.get(url + "/api/v4" + path)
                    .header("PRIVATE-TOKEN", token)
                    .header("User-Agent", "fess-ds-gitlab")
                    .timeout(connectionTimeout, readTimeout);
            // a redirect would carry the token to wherever it points
            request.onConnect((req, con) -> con.setInstanceFollowRedirects(false));
            int status = 0;
            long retryAfter = 0;
            Throwable cause = null;
            try (CurlResponse response = request.execute()) {
                status = response.getHttpStatusCode();
                if (status >= 200 && status < 300) {
                    return reader.read(response);
                }
                if (status != 429 && status < 500) {
                    throw new GitLabApiException(status, "GitLab returned HTTP " + status + " for " + toName(path) + ".", null);
                }
                final String value = response.getHeaderValue("retry-after");
                if (value != null && value.matches("\\d{1,9}")) {
                    retryAfter = Math.min(Long.parseLong(value) * 1000L, MAX_RETRY_WAIT_MILLIS);
                }
            } catch (final CurlException | IOException e) {
                cause = e;
            }
            if (retries >= maxRetryCount) {
                throw new GitLabApiException(status, "Failed to access " + toName(path)
                        + (cause == null ? ": HTTP " + status : " (" + cause.getClass().getSimpleName() + ")") + ".", cause);
            }
            sleep(retryAfter > 0 ? retryAfter : 1000L << Math.min(retries, 6));
            if (!alive.getAsBoolean()) {
                throw new DataStoreException("The crawl was stopped.");
            }
            retries++;
        }
    }

    /**
     * Sleeps, waking early when the crawl is stopped.
     *
     * @param millis how long to sleep
     */
    protected void sleep(final long millis) {
        final long end = System.currentTimeMillis() + millis;
        long remaining = millis;
        while (remaining > 0 && alive.getAsBoolean()) {
            try {
                Thread.sleep(Math.min(remaining, 1000L));
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new DataStoreException("Interrupted while waiting for GitLab.", e);
            }
            remaining = end - System.currentTimeMillis();
        }
    }

    private static JsonNode readJson(final CurlResponse response) throws IOException {
        try (InputStream in = response.getContentAsStream()) {
            return objectMapper.readTree(in);
        }
    }

    private static void forEachItem(final String path, final JsonNode items, final Consumer<JsonNode> consumer) {
        if (!items.isArray()) {
            throw new GitLabApiException(0, "GitLab did not return a list for " + toName(path) + ".", null);
        }
        items.forEach(consumer);
    }

    private static String withPageSize(final String path) {
        return path + (path.indexOf('?') < 0 ? "?" : "&") + "per_page=" + PAGE_SIZE;
    }

    private static String toName(final String path) {
        final int query = path.indexOf('?');
        return query < 0 ? path : path.substring(0, query);
    }

    private static int getNumber(final DataStoreParams paramMap, final String name, final int defaultValue) {
        final String value = paramMap.getAsString(name, StringUtil.EMPTY).trim();
        if (value.isEmpty()) {
            return defaultValue;
        }
        if (!value.matches("\\d{1,9}")) {
            throw new DataStoreException(name + " is not a number: " + value);
        }
        return Integer.parseInt(value);
    }
}
