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

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codelibs.core.lang.StringUtil;
import org.codelibs.fess.Constants;
import org.codelibs.fess.app.service.FailureUrlService;
import org.codelibs.fess.crawler.exception.CrawlingAccessException;
import org.codelibs.fess.ds.AbstractDataStore;
import org.codelibs.fess.ds.callback.IndexUpdateCallback;
import org.codelibs.fess.entity.DataStoreParams;
import org.codelibs.fess.exception.DataStoreCrawlingException;
import org.codelibs.fess.exception.DataStoreException;
import org.codelibs.fess.helper.CrawlerStatsHelper;
import org.codelibs.fess.helper.CrawlerStatsHelper.StatsAction;
import org.codelibs.fess.helper.CrawlerStatsHelper.StatsKeyObject;
import org.codelibs.fess.helper.PermissionHelper;
import org.codelibs.fess.opensearch.config.exentity.DataConfig;
import org.codelibs.fess.util.ComponentUtil;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Indexes the issues, merge requests, text files and wiki pages of GitLab projects. The members who
 * may read them are offered to the crawl script as {@code gitlab.roles}.
 *
 * <p>
 * Every run is a full crawl. When anything cannot be read, {@code storeData} throws, so Fess keeps the
 * documents of the previous crawls instead of removing what was not read.
 * </p>
 */
public class GitLabDataStore extends AbstractDataStore {

    private static final Logger logger = LogManager.getLogger(GitLabDataStore.class);

    /** Comma-separated full paths of projects; empty means every project the token can see. */
    protected static final String PROJECTS_PARAM = "projects";
    /** Which of {@code issues}, {@code merge_requests}, {@code files} and {@code wiki} are indexed. */
    protected static final String CONTENT_PARAM = "content";
    /** Suffixes of the files which are indexed. */
    protected static final String FILE_SUFFIXES_PARAM = "file_suffixes";
    /** Maximum size of an indexed file in bytes. */
    protected static final String MAX_FILE_SIZE_PARAM = "max_file_size";
    /** What a user of Fess is called: {@code username} or {@code email}. */
    protected static final String USER_NAME_PARAM = "user_name";
    /** Permissions added to every document. */
    protected static final String DEFAULT_PERMISSIONS_PARAM = "default_permissions";
    /** Permissions added to what everyone may see of public projects. */
    protected static final String PUBLIC_PERMISSIONS_PARAM = "public_permissions";
    /** Permissions added to what every signed-in user may see of internal projects. */
    protected static final String INTERNAL_PERMISSIONS_PARAM = "internal_permissions";

    private static final String KEEP_EXPIRES_DOCS_PARAM = "keep_expires_docs";

    /** The script value which holds the roles; the members are looked up only when a script refers to it. */
    private static final String ROLES_VALUE = "gitlab.roles";

    private static final Set<String> VISIBILITIES = Set.of("private", "internal", "public");

    private static final Set<String> FEATURE_LEVELS = Set.of("disabled", "private", "enabled");

    private static final Set<String> ISSUE_TYPES = Set.of("issue", "incident", "task");

    private static final int GUEST = 10;

    private static final int REPORTER = 20;

    /** The kinds of content, the access level a member needs for each, and the project features behind it. */
    private enum Content {
        ISSUES(GUEST, "issues"), MERGE_REQUESTS(REPORTER, "merge_requests", "repository"), FILES(REPORTER, "repository"), WIKI(GUEST,
                "wiki");

        private final int accessLevel;

        private final List<String> features;

        Content(final int accessLevel, final String... features) {
            this.accessLevel = accessLevel;
            this.features = List.of(features);
        }

        private String id() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * Default constructor.
     */
    public GitLabDataStore() {
        super();
    }

    @Override
    protected String getName() {
        return this.getClass().getSimpleName();
    }

    @Override
    public void store(final DataConfig config, final IndexUpdateCallback callback, final DataStoreParams initParamMap) {
        // The roles are part of the document ID, so a revoked user would keep the old documents until they expire.
        if (usesRoles(config.getHandlerScriptMap()) && !config.getHandlerParameterMap().containsKey(KEEP_EXPIRES_DOCS_PARAM)) {
            initParamMap.put(KEEP_EXPIRES_DOCS_PARAM, Constants.FALSE);
        }
        super.store(config, callback, initParamMap);
    }

    /** The settings of one crawl. */
    private record Settings(List<Content> content, List<String> suffixes, int maxFileSize, boolean useRoles,
            GitLabReaders.UserName userName, List<String> defaultRoles, List<String> publicRoles, List<String> internalRoles,
            List<String> projects) {
    }

    /** What storing a document needs. */
    private record Crawl(DataConfig dataConfig, IndexUpdateCallback callback, DataStoreParams paramMap, Map<String, String> scriptMap,
            Map<String, Object> defaultDataMap, GitLabClient client, Settings settings, GitLabReaders readers, List<String> unindexed) {
    }

    /** A project being crawled. */
    private record Project(String path, String webUrl, String apiPath, JsonNode node) {
    }

    @Override
    protected void storeData(final DataConfig dataConfig, final IndexUpdateCallback callback, final DataStoreParams paramMap,
            final Map<String, String> scriptMap, final Map<String, Object> defaultDataMap) {
        final Settings settings = readSettings(paramMap, usesRoles(scriptMap));
        if (settings.useRoles()) {
            warnIfGuestRoles(settings, defaultDataMap);
        }
        final GitLabClient client = createClient(paramMap);
        client.setAlive(() -> alive);

        final Map<String, JsonNode> listed = new LinkedHashMap<>();
        if (settings.projects().isEmpty()) {
            client.forEach("/projects?order_by=id&sort=asc", project -> listed.put(project.path("path_with_namespace").asText(), project));
            if (listed.isEmpty()) {
                throw new DataStoreException("GitLab lists no project for this token.");
            }
        }
        final Crawl crawl = new Crawl(dataConfig, callback, paramMap, scriptMap, defaultDataMap, client, settings,
                settings.useRoles() ? new GitLabReaders(client, settings.userName()) : null, new ArrayList<>());

        final List<String> failed = new ArrayList<>();
        for (final String name : settings.projects().isEmpty() ? List.copyOf(listed.keySet()) : settings.projects()) {
            checkAlive();
            JsonNode project = listed.get(name);
            try {
                if (project == null) {
                    project = client.get("/projects/" + encode(name));
                }
                crawlProject(crawl, project);
            } catch (final DataStoreException e) {
                checkAlive();
                logger.warn("Failed to crawl the GitLab project {}.", name, e);
                final String url = project == null ? "" : project.path("web_url").asText("");
                ComponentUtil.getComponent(FailureUrlService.class)
                        .store(dataConfig, e.getClass().getCanonicalName(), url.isEmpty() ? client.getUrl() + "/" + name : url, e);
                failed.add(name + " (" + e.getMessage() + ")");
            }
        }
        if (!failed.isEmpty()) {
            // returning normally would let Fess remove the documents which were not read
            throw new DataStoreException("Failed to crawl " + String.join(", ", failed));
        }
        if (!crawl.unindexed().isEmpty()) {
            // and their previous copies with them
            throw new DataStoreException(
                    crawl.unindexed().size() + " documents could not be indexed, for example " + crawl.unindexed().get(0));
        }
    }

    /**
     * Creates the GitLab client.
     *
     * @param paramMap the parameters
     * @return the client
     */
    protected GitLabClient createClient(final DataStoreParams paramMap) {
        return new GitLabClient(paramMap);
    }

    private static boolean usesRoles(final Map<String, String> scriptMap) {
        return scriptMap.values().stream().anyMatch(value -> value != null && value.contains(ROLES_VALUE));
    }

    private static void warnIfGuestRoles(final Settings settings, final Map<String, Object> defaultDataMap) {
        final Set<String> guestRoles = new LinkedHashSet<>(settings.defaultRoles());
        guestRoles.addAll(getConfigRoles(defaultDataMap));
        guestRoles.retainAll(ComponentUtil.getFessConfig().getSearchGuestRoleList());
        if (!guestRoles.isEmpty()) {
            logger.warn("{} holds the guest role(s) {}, so anonymous searches find every document. Remove "
                    + "{role}guest from the Permissions of the crawl config (and from {}) to restrict the documents to the members "
                    + "of their project.", ROLES_VALUE, guestRoles, DEFAULT_PERMISSIONS_PARAM);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> getConfigRoles(final Map<String, Object> defaultDataMap) {
        return defaultDataMap.get(ComponentUtil.getFessConfig().getIndexFieldRole()) instanceof final List<?> roles ? (List<String>) roles
                : List.of();
    }

    private void checkAlive() {
        if (!alive) {
            throw new DataStoreException("The GitLab crawl was stopped.");
        }
    }

    private void crawlProject(final Crawl crawl, final JsonNode node) {
        final long id = node.path("id").asLong();
        final String path = node.path("path_with_namespace").asText("");
        final String webUrl = node.path("web_url").asText("");
        final String visibility = node.path("visibility").asText("");
        if (id <= 0 || path.isEmpty() || webUrl.isEmpty() || !VISIBILITIES.contains(visibility)) {
            throw new DataStoreException("GitLab did not return the ID, path, URL and visibility of the project.");
        }
        final List<Content> contents = crawl.settings().content().stream().filter(content -> isAvailable(node, content)).toList();
        if (contents.isEmpty()) {
            return;
        }
        // the issue listing is empty, not refused, for a token which may not read issues; GitLab gives the count only to one which may
        if (contents.contains(Content.ISSUES) && !node.path("open_issues_count").isIntegralNumber()) {
            throw new DataStoreException("The token may not read the issues of the project.");
        }
        // first, so that no document is stored when the readers are unknown
        final GitLabReaders.Members members = crawl.settings().useRoles() ? crawl.readers().of(id) : null;
        final Project project = new Project(path, webUrl, "/projects/" + id, node);
        logger.info("Crawling the GitLab project {}.", path);
        for (final Content content : contents) {
            checkAlive();
            final Set<String> granted =
                    members == null ? new LinkedHashSet<>() : getGrantedRoles(crawl.settings(), node, visibility, content, members);
            // decided before the Permissions field is added, which would name a reader for any content
            if (members != null && granted.isEmpty()) {
                logger.info("Nobody may read the {} of {}; they are not indexed.", content.id(), path);
                continue;
            }
            granted.addAll(getConfigRoles(crawl.defaultDataMap()));
            final List<String> roles = List.copyOf(granted);
            switch (content) {
            case ISSUES -> crawlIssuables(crawl, project, "issues", "issue", roles);
            case MERGE_REQUESTS -> crawlIssuables(crawl, project, "merge_requests", "merge_request", roles);
            case FILES -> crawlFiles(crawl, project, roles);
            case WIKI -> crawlWiki(crawl, project, roles);
            }
        }
    }

    /** Whether every feature behind the content is turned on. */
    private static boolean isAvailable(final JsonNode project, final Content content) {
        boolean available = true;
        for (final String feature : content.features) {
            final String level = project.path(feature + "_access_level").asText("");
            if (!FEATURE_LEVELS.contains(level)) {
                throw new DataStoreException("GitLab did not return a known " + feature + "_access_level of the project.");
            }
            available &= !"disabled".equals(level);
        }
        return available;
    }

    /** The members who may read the content, and the permissions of the parameters. */
    private static Set<String> getGrantedRoles(final Settings settings, final JsonNode project, final String visibility,
            final Content content, final GitLabReaders.Members members) {
        final Set<String> roles = new LinkedHashSet<>(members.atLeast(content.accessLevel));
        roles.addAll(settings.defaultRoles());
        // "private" means only project members, whatever the visibility of the project
        if (content.features.stream().allMatch(feature -> "enabled".equals(project.path(feature + "_access_level").asText()))) {
            if ("public".equals(visibility)) {
                roles.addAll(settings.publicRoles());
            } else if ("internal".equals(visibility)) {
                roles.addAll(settings.internalRoles());
            }
        }
        return roles;
    }

    private void crawlIssuables(final Crawl crawl, final Project project, final String resource, final String type,
            final List<String> roles) {
        final String path = project.apiPath() + "/" + resource;
        final boolean issues = "issue".equals(type);
        crawl.client().forEach(path + "?scope=all&order_by=created_at&sort=asc", item -> {
            checkAlive();
            if (issues) {
                final JsonNode confidential = item.path("confidential");
                final String issueType = item.path("issue_type").asText("");
                if (!confidential.isBoolean() || issueType.isEmpty()) {
                    throw new DataStoreException("GitLab did not say what kind of issue one of " + project.path() + " is.");
                }
                if (confidential.asBoolean() || !ISSUE_TYPES.contains(issueType)) {
                    return;
                }
            }
            if (isBanned(item)) {
                return;
            }
            final long iid = item.path("iid").asLong();
            final List<String> sections = new ArrayList<>();
            sections.add(item.path("description").asText(""));
            crawl.client().forEach(path + "/" + iid + "/notes?order_by=created_at&sort=asc", note -> {
                if (isPublicNote(note)) {
                    sections.add(note.path("body").asText(""));
                }
            });
            final List<String> labels = new ArrayList<>();
            item.path("labels").forEach(label -> labels.add(label.asText()));
            final Map<String, Object> fields = newFields(project, type, item.path("web_url").asText(""));
            fields.put("number", iid);
            fields.put("title", item.path("title").asText(""));
            fields.put("content", sections.stream().filter(section -> !section.isBlank()).collect(Collectors.joining("\n\n")));
            fields.put("author", item.path("author").path("username").asText(""));
            fields.put("labels", labels);
            fields.put("state", item.path("state").asText(""));
            fields.put("created", toDate(item.path("created_at").asText("")));
            fields.put("updated", toDate(item.path("updated_at").asText("")));
            store(crawl, fields, roles);
        });
    }

    /** GitLab hides what banned users wrote, but not from the token of an administrator. */
    private static boolean isBanned(final JsonNode item) {
        final JsonNode state = item.path("author").path("state");
        if (!state.isTextual()) {
            throw new DataStoreException("GitLab did not return the state of an author.");
        }
        return "banned".equals(state.asText());
    }

    /** Whether everyone who may read the item may read the note; system notes are no comments. */
    private static boolean isPublicNote(final JsonNode note) {
        final JsonNode system = note.path("system");
        final JsonNode internal = note.path("internal");
        // the older name of the same flag
        final JsonNode confidential = note.path("confidential");
        if (!system.isBoolean() || !internal.isBoolean() && !confidential.isBoolean()) {
            throw new DataStoreException("GitLab did not say whether a note is internal or written by the system.");
        }
        return !system.asBoolean() && !internal.asBoolean() && !confidential.asBoolean() && !isBanned(note);
    }

    private void crawlFiles(final Crawl crawl, final Project project, final List<String> roles) {
        if (project.node().path("empty_repo").asBoolean(false)) {
            return;
        }
        final String branch = project.node().path("default_branch").asText("");
        if (branch.isEmpty()) {
            // left out for a token which may not read the code; going on would remove the files
            throw new DataStoreException("GitLab did not return the default_branch of " + project.path() + ".");
        }
        final String path = project.apiPath() + "/repository";
        crawl.client().forEachKeyset(path + "/tree?recursive=true&ref=" + encode(branch), entry -> {
            final String file = entry.path("path").asText("");
            final String lower = file.toLowerCase(Locale.ROOT);
            // 120000 is a symbolic link, whose content is only the path it points to
            if (!"blob".equals(entry.path("type").asText()) || "120000".equals(entry.path("mode").asText())
                    || crawl.settings().suffixes().stream().noneMatch(lower::endsWith)) {
                return;
            }
            checkAlive();
            final byte[] bytes =
                    crawl.client().getContent(path + "/blobs/" + entry.path("id").asText() + "/raw", crawl.settings().maxFileSize());
            if (bytes == null) {
                logger.info("Skipping {}/{}: larger than {}.", project.path(), file, MAX_FILE_SIZE_PARAM);
                return;
            }
            final String content = new String(bytes, StandardCharsets.UTF_8);
            if (content.indexOf('\0') >= 0) {
                logger.info("Skipping {}/{}: not a text file.", project.path(), file);
                return;
            }
            final Map<String, Object> fields =
                    newFields(project, "file", project.webUrl() + "/-/blob/" + encodePath(branch) + "/" + encodePath(file));
            fields.put("title", file);
            fields.put("path", file);
            fields.put("content", content);
            store(crawl, fields, roles);
        });
    }

    private void crawlWiki(final Crawl crawl, final Project project, final List<String> roles) {
        final JsonNode pages = crawl.client().get(project.apiPath() + "/wikis?with_content=1");
        if (!pages.isArray()) {
            throw new DataStoreException("GitLab did not return the wiki pages of " + project.path() + ".");
        }
        for (final JsonNode page : pages) {
            checkAlive();
            final String slug = page.path("slug").asText("");
            if (slug.isEmpty() || !page.path("content").isTextual()) {
                throw new DataStoreException("GitLab did not return the content of a wiki page of " + project.path() + ".");
            }
            final Map<String, Object> fields = newFields(project, "wiki", project.webUrl() + "/-/wikis/" + encodePath(slug));
            fields.put("title", page.path("title").asText(slug));
            fields.put("content", page.path("content").asText());
            store(crawl, fields, roles);
        }
    }

    private static Map<String, Object> newFields(final Project project, final String type, final String url) {
        final Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("type", type);
        fields.put("project", project.path());
        fields.put("url", url);
        return fields;
    }

    private void store(final Crawl crawl, final Map<String, Object> fields, final List<String> roles) {
        final CrawlerStatsHelper crawlerStatsHelper = ComponentUtil.getCrawlerStatsHelper();
        final String url = (String) fields.get("url");
        final StatsKeyObject statsKey = new StatsKeyObject(url);
        final Map<String, Object> dataMap = new HashMap<>(crawl.defaultDataMap());
        try {
            crawlerStatsHelper.begin(statsKey);
            if (crawl.settings().useRoles()) {
                fields.put("roles", new ArrayList<>(roles));
            }
            final Map<String, Object> resultMap = new LinkedHashMap<>(crawl.paramMap().asMap());
            resultMap.computeIfPresent(GitLabClient.TOKEN_PARAM, (k, v) -> null);
            resultMap.put("gitlab", fields);
            crawlerStatsHelper.record(statsKey, StatsAction.PREPARED);

            final String scriptType = getScriptType(crawl.paramMap());
            for (final Map.Entry<String, String> entry : crawl.scriptMap().entrySet()) {
                final Object value = convertValue(scriptType, entry.getValue(), resultMap);
                if (value != null) {
                    dataMap.put(entry.getKey(), value);
                }
            }
            crawlerStatsHelper.record(statsKey, StatsAction.EVALUATED);
            crawl.callback().store(crawl.paramMap(), dataMap);
            crawlerStatsHelper.record(statsKey, StatsAction.FINISHED);
        } catch (final CrawlingAccessException e) {
            crawl.unindexed().add(url);
            logger.warn("Failed to index {}.", url, e);
            final Throwable cause = e instanceof DataStoreCrawlingException && e.getCause() != null ? e.getCause() : e;
            ComponentUtil.getComponent(FailureUrlService.class).store(crawl.dataConfig(), cause.getClass().getCanonicalName(), url, cause);
            crawlerStatsHelper.record(statsKey, StatsAction.ACCESS_EXCEPTION);
        } catch (final DataStoreException e) {
            throw e;
        } catch (final Exception e) {
            crawl.unindexed().add(url);
            logger.warn("Failed to index {}.", url, e);
            ComponentUtil.getComponent(FailureUrlService.class).store(crawl.dataConfig(), e.getClass().getCanonicalName(), url, e);
            crawlerStatsHelper.record(statsKey, StatsAction.EXCEPTION);
        } finally {
            crawlerStatsHelper.done(statsKey);
        }
        final long readInterval = getReadInterval(crawl.paramMap());
        if (readInterval > 0) {
            sleep(readInterval);
        }
    }

    private Settings readSettings(final DataStoreParams paramMap, final boolean useRoles) {
        final List<String> ids = split(paramMap.getAsString(CONTENT_PARAM, "issues,merge_requests,files,wiki"));
        final List<Content> content = Arrays.stream(Content.values()).filter(value -> ids.contains(value.id())).toList();
        if (content.isEmpty() || content.size() != ids.size()) {
            throw new DataStoreException(CONTENT_PARAM + " accepts issues, merge_requests, files and wiki.");
        }
        final List<String> projects = split(paramMap.getAsString(PROJECTS_PARAM));
        for (final String project : projects) {
            if (!project.matches("[A-Za-z0-9_.-]+(/[A-Za-z0-9_.-]+)+") || project.contains("..")) {
                throw new DataStoreException(PROJECTS_PARAM + " takes full project paths such as group/project: " + project);
            }
        }
        GitLabReaders.UserName userName = null;
        if (useRoles) {
            final String value = paramMap.getAsString(USER_NAME_PARAM, StringUtil.EMPTY).trim();
            userName = Arrays.stream(GitLabReaders.UserName.values())
                    .filter(v -> v.name().equalsIgnoreCase(value))
                    .findFirst()
                    .orElseThrow(() -> new DataStoreException(USER_NAME_PARAM + " is required when a script uses " + ROLES_VALUE
                            + ": username or email, whichever names your Fess users."));
        }
        final List<String> defaultRoles = toRoles(paramMap, DEFAULT_PERMISSIONS_PARAM);
        final List<String> internalRoles = toRoles(paramMap, INTERNAL_PERMISSIONS_PARAM);
        if (useRoles && internalRoles.stream().anyMatch(ComponentUtil.getFessConfig().getSearchGuestRoleList()::contains)) {
            throw new DataStoreException(INTERNAL_PERMISSIONS_PARAM + " would show internal projects to anonymous users.");
        }
        final String maxFileSize = paramMap.getAsString(MAX_FILE_SIZE_PARAM, "10485760").trim();
        if (!maxFileSize.matches("\\d{1,9}")) {
            throw new DataStoreException(MAX_FILE_SIZE_PARAM + " is not a number of bytes: " + maxFileSize);
        }
        final List<String> suffixes = split(paramMap.getAsString(FILE_SUFFIXES_PARAM, ".md,.markdown,.txt,.rst,.adoc")).stream()
                .map(suffix -> suffix.toLowerCase(Locale.ROOT))
                .toList();
        return new Settings(content, suffixes, Integer.parseInt(maxFileSize), useRoles, userName, defaultRoles,
                toRoles(paramMap, PUBLIC_PERMISSIONS_PARAM), internalRoles, projects);
    }

    private static List<String> toRoles(final DataStoreParams paramMap, final String name) {
        final PermissionHelper permissionHelper = ComponentUtil.getPermissionHelper();
        return split(paramMap.getAsString(name)).stream().map(permission -> {
            final String role = permissionHelper.encode(permission);
            if (StringUtil.isBlank(role)) {
                throw new DataStoreException(name + " has an entry which is not a permission: " + permission);
            }
            return role;
        }).toList();
    }

    private static List<String> split(final String value) {
        if (StringUtil.isBlank(value)) {
            return List.of();
        }
        return Arrays.stream(value.split(",")).map(String::trim).filter(StringUtil::isNotBlank).distinct().toList();
    }

    private static Date toDate(final String value) {
        if (value.isEmpty()) {
            return null;
        }
        try {
            // GitLab answers in the time zone of the instance
            return Date.from(OffsetDateTime.parse(value).toInstant());
        } catch (final DateTimeParseException e) {
            logger.debug("Not a timestamp: {}", value, e);
            return null;
        }
    }

    private static String encode(final String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String encodePath(final String path) {
        return Arrays.stream(path.split("/")).map(GitLabDataStore::encode).collect(Collectors.joining("/"));
    }
}
