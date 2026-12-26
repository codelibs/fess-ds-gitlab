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

import static org.codelibs.fess.ds.gitlab.GitLabMockServer.adminUser;
import static org.codelibs.fess.ds.gitlab.GitLabMockServer.array;
import static org.codelibs.fess.ds.gitlab.GitLabMockServer.author;
import static org.codelibs.fess.ds.gitlab.GitLabMockServer.entry;
import static org.codelibs.fess.ds.gitlab.GitLabMockServer.file;
import static org.codelibs.fess.ds.gitlab.GitLabMockServer.issue;
import static org.codelibs.fess.ds.gitlab.GitLabMockServer.member;
import static org.codelibs.fess.ds.gitlab.GitLabMockServer.mergeRequest;
import static org.codelibs.fess.ds.gitlab.GitLabMockServer.note;
import static org.codelibs.fess.ds.gitlab.GitLabMockServer.ok;
import static org.codelibs.fess.ds.gitlab.GitLabMockServer.page;
import static org.codelibs.fess.ds.gitlab.GitLabMockServer.project;
import static org.codelibs.fess.ds.gitlab.GitLabMockServer.status;
import static org.codelibs.fess.ds.gitlab.GitLabMockServer.user;
import static org.codelibs.fess.ds.gitlab.GitLabMockServer.wikiPage;
import static org.codelibs.fess.ds.gitlab.GitLabMockServer.with;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.codelibs.fess.app.service.FailureUrlService;
import org.codelibs.fess.ds.callback.IndexUpdateCallback;
import org.codelibs.fess.entity.DataStoreParams;
import org.codelibs.fess.exception.DataStoreException;
import org.codelibs.fess.helper.CrawlerStatsHelper;
import org.codelibs.fess.helper.CrawlingInfoHelper;
import org.codelibs.fess.helper.PermissionHelper;
import org.codelibs.fess.helper.SystemHelper;
import org.codelibs.fess.opensearch.config.exentity.CrawlingConfig;
import org.codelibs.fess.opensearch.config.exentity.DataConfig;
import org.codelibs.fess.opensearch.config.exentity.FailureUrl;
import org.codelibs.fess.script.ScriptEngineFactory;
import org.codelibs.fess.util.ComponentUtil;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

public class GitLabDataStoreTest extends UnitDsTestCase {

    private static final String ROLE = "role";

    private static final String TOKEN = "test-token";

    private static final String WEB = "https://gitlab.example.com/group/app";

    private GitLabMockServer server;

    private GitLabDataStore dataStore;

    private final List<String> failures = new ArrayList<>();

    private final List<Long> sleeps = new ArrayList<>();

    private final TestIndexUpdateCallback callback = new TestIndexUpdateCallback();

    @Override
    public void setUp(final TestInfo testInfo) throws Exception {
        super.setUp(testInfo);
        server = new GitLabMockServer();
        server.start();

        final SystemHelper helper = new SystemHelper();
        ComponentUtil.register(helper, "systemHelper");
        ComponentUtil.register(new PermissionHelper() {
            {
                this.systemHelper = helper;
            }
        }, "permissionHelper");
        final CrawlerStatsHelper crawlerStatsHelper = new CrawlerStatsHelper();
        crawlerStatsHelper.init();
        ComponentUtil.register(crawlerStatsHelper, "crawlerStatsHelper");
        ComponentUtil.register(new CrawlingInfoHelper() {
            @Override
            public Date getDocumentExpires(final CrawlingConfig config) {
                return null;
            }
        }, "crawlingInfoHelper");
        ComponentUtil.register(new FailureUrlService() {
            @Override
            public FailureUrl store(final CrawlingConfig crawlingConfig, final String errorName, final String url, final Throwable e) {
                failures.add(url);
                return null;
            }
        }, FailureUrlService.class.getCanonicalName());
        final ScriptEngineFactory scriptEngineFactory = new ScriptEngineFactory();
        scriptEngineFactory.add("groovy", (template, resultMap) -> {
            if ("boom".equals(template)) {
                throw new IllegalStateException("the script failed");
            }
            Object value = resultMap;
            for (final String part : template.split("\\.")) {
                if (!(value instanceof Map)) {
                    return null;
                }
                value = ((Map<?, ?>) value).get(part);
            }
            return value;
        });
        ComponentUtil.register(scriptEngineFactory, "scriptEngineFactory");

        dataStore = new GitLabDataStore() {
            @Override
            protected GitLabClient createClient(final DataStoreParams paramMap) {
                return new GitLabClient(paramMap) {
                    @Override
                    protected void sleep(final long millis) {
                        sleeps.add(millis);
                    }
                };
            }
        };
    }

    @Override
    protected void tearDown(final TestInfo testInfo) throws Exception {
        try {
            server.stop();
        } finally {
            super.tearDown(testInfo);
        }
    }

    // ===== helpers =====

    private DataStoreParams params(final String... keyValues) {
        final DataStoreParams paramMap = new DataStoreParams();
        paramMap.put("url", server.url());
        paramMap.put("token", TOKEN);
        paramMap.put("user_name", "username");
        for (int i = 0; i < keyValues.length; i += 2) {
            paramMap.put(keyValues[i], keyValues[i + 1]);
        }
        return paramMap;
    }

    private void crawl(final DataStoreParams paramMap) {
        crawl(paramMap, "gitlab.roles", "Rconfig");
    }

    /** Crawls with a {@code role} script, or without one when it is null, and with a Permissions field. */
    private void crawl(final DataStoreParams paramMap, final String roleScript, final String... permissions) {
        final Map<String, String> scriptMap = new LinkedHashMap<>();
        if (roleScript != null) {
            scriptMap.put(ROLE, roleScript);
        }
        scriptMap.put("url", "gitlab.url");
        scriptMap.put("title", "gitlab.title");
        scriptMap.put("content", "gitlab.content");
        scriptMap.put("type", "gitlab.type");
        scriptMap.put("secret", "token");
        final Map<String, Object> defaultDataMap = new HashMap<>();
        defaultDataMap.put(ROLE, List.of(permissions));
        dataStore.storeData(new DataConfig(), callback, paramMap, scriptMap, defaultDataMap);
    }

    private String fails(final DataStoreParams paramMap) {
        return Assertions.assertThrows(DataStoreException.class, () -> crawl(paramMap)).getMessage();
    }

    private Map<String, Object> doc(final String urlSuffix) {
        return callback.getDataMaps()
                .stream()
                .filter(m -> m.get("url").toString().endsWith(urlSuffix))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no document " + urlSuffix + " in " + callback.getDataMaps()));
    }

    private boolean hasDoc(final String urlSuffix) {
        return callback.getDataMaps().stream().anyMatch(m -> m.get("url").toString().endsWith(urlSuffix));
    }

    @SuppressWarnings("unchecked")
    private List<String> roles(final String urlSuffix) {
        return ((List<String>) doc(urlSuffix).get(ROLE)).stream().sorted().toList();
    }

    /** One project with one item of each content type, read by one developer. */
    private void defaultRoutes() {
        callback.clear();
        projects(project(1, "group/app", "private"));
        members(member(11, "alice", 30));
        server.list("/projects/1/issues", issue(1));
        server.list("/projects/1/issues/1/notes", note("issue comment"));
        server.list("/projects/1/merge_requests", mergeRequest(1));
        server.list("/projects/1/merge_requests/1/notes", note("mr comment"));
        server.json("/projects/1/repository/tree", array(file("README.md", "a1")));
        server.json("/projects/1/repository/blobs/a1/raw", "read me");
        server.json("/projects/1/wikis", array(wikiPage("home", "wiki text")));
    }

    private void projects(final String... projects) {
        server.list("/projects", projects);
    }

    /** Sets the members of project 1, each of which also has access to it. */
    private void members(final String... members) {
        server.list("/projects/1/members/all", members);
        server.list("/projects/1/users",
                Arrays.stream(members).map(m -> user(Integer.parseInt(m.substring(6, m.indexOf(','))), "u")).toArray(String[]::new));
    }

    private void oneMemberPerLevel() {
        members(member(5, "minimal", 5), member(10, "gary", 10), member(15, "planner", 15), member(20, "reporter", 20),
                member(25, "security", 25), member(30, "developer", 30), member(40, "maintainer", 40), member(50, "owner", 50));
    }

    private static final List<String> GUEST_AND_UP =
            List.of("1developer", "1gary", "1maintainer", "1owner", "1planner", "1reporter", "1security", "Rconfig");

    private static final List<String> REPORTER_AND_UP = List.of("1developer", "1maintainer", "1owner", "1reporter", "1security", "Rconfig");

    // ===== documents =====

    @Test
    public void test_indexesEveryContentType() {
        defaultRoutes();

        crawl(params());

        assertEquals(4, callback.size());
        assertEquals("issue 1", doc("/issues/1").get("title"));
        assertEquals("description 1\n\nissue comment", doc("/issues/1").get("content"));
        assertEquals("issue", doc("/issues/1").get("type"));
        assertEquals(WEB + "/-/issues/1", doc("/issues/1").get("url"));
        assertEquals("change 1\n\nmr comment", doc("/merge_requests/1").get("content"));
        assertEquals("merge_request", doc("/merge_requests/1").get("type"));
        assertEquals("README.md", doc("/README.md").get("title"));
        assertEquals("read me", doc("/README.md").get("content"));
        assertEquals("file", doc("/README.md").get("type"));
        assertEquals(WEB + "/-/blob/main/README.md", doc("/README.md").get("url"));
        assertEquals("wiki text", doc("/home").get("content"));
        assertEquals("wiki", doc("/home").get("type"));
        assertEquals(WEB + "/-/wikis/home", doc("/home").get("url"));
        assertNull(doc("/issues/1").get("secret"));
        assertTrue("the token is sent", server.requests().stream().allMatch(r -> TOKEN.equals(r.token())));
    }

    @Test
    public void test_listingsAskForEverything() {
        defaultRoutes();

        crawl(params());

        final Map<String, String> queries = new HashMap<>();
        server.requests().forEach(r -> queries.put(r.path(), r.query()));
        for (final String path : List.of("/projects/1/issues", "/projects/1/merge_requests")) {
            assertTrue(path, queries.get(path).contains("scope=all"));
            assertTrue(path, queries.get(path).contains("sort=asc"));
            assertTrue(path, queries.get(path).contains("per_page=100"));
        }
        assertTrue("tree", queries.get("/projects/1/repository/tree").contains("recursive=true"));
        assertTrue("tree", queries.get("/projects/1/repository/tree").contains("ref=main"));
        assertTrue("wikis", queries.get("/projects/1/wikis").contains("with_content=1"));
    }

    @Test
    public void test_scriptFields() {
        defaultRoutes();
        final Map<String, String> scriptMap = new LinkedHashMap<>();
        for (final String field : List.of("url", "type", "project", "number", "author", "labels", "state", "created", "updated", "path")) {
            scriptMap.put(field, "gitlab." + field);
        }

        dataStore.storeData(new DataConfig(), callback, params(), scriptMap, new HashMap<>());

        final Map<String, Object> issueDoc = doc("/issues/1");
        assertEquals("group/app", issueDoc.get("project"));
        assertEquals(1L, ((Number) issueDoc.get("number")).longValue());
        assertEquals("root", issueDoc.get("author"));
        assertEquals(List.of("bug"), issueDoc.get("labels"));
        assertEquals("opened", issueDoc.get("state"));
        assertEquals(Date.from(java.time.Instant.parse("2026-01-02T00:00:00Z")), issueDoc.get("updated"));
        assertEquals("README.md", doc("/README.md").get("path"));
    }

    @Test
    public void test_systemAndInternalNotesAreLeftOut() {
        defaultRoutes();
        server.list("/projects/1/issues/1/notes", note("public"), with(note("changed the title"), "system", "true"),
                with(note("internal one"), "internal", "true"),
                with(with(note("confidential one"), "internal", null), "confidential", "true"), note(""));

        crawl(params());

        assertEquals("description 1\n\npublic", doc("/issues/1").get("content"));
    }

    @Test
    public void test_aNoteWhichDoesNotSayWhatItIsFails() {
        for (final String bad : List.of(with(note("x"), "system", null), with(with(note("x"), "internal", null), "confidential", null))) {
            defaultRoutes();
            server.list("/projects/1/issues/1/notes", bad);

            fails(params());
            assertFalse("not stored", hasDoc("/issues/1"));
        }
    }

    @Test
    public void test_confidentialIssuesAreNotRead() {
        defaultRoutes();
        server.list("/projects/1/issues", with(issue(1), "confidential", "true"));

        crawl(params());

        assertFalse("confidential", hasDoc("/issues/1"));
        assertEquals(0, server.count("/projects/1/issues/1/notes"));
    }

    @Test
    public void test_anIssueWithoutTheConfidentialFlagFails() {
        defaultRoutes();
        server.list("/projects/1/issues", with(issue(1), "confidential", null));

        fails(params());
        assertFalse("not stored", hasDoc("/issues/1"));
    }

    @Test
    public void test_onlyIssuesIncidentsAndTasksAreIndexed() {
        defaultRoutes();
        server.list("/projects/1/issues", with(issue(1), "issue_type", "\"test_case\""), with(issue(2), "issue_type", "\"ticket\""),
                with(issue(3), "issue_type", "\"incident\""), with(issue(4), "issue_type", "\"task\""));
        for (int i = 1; i <= 4; i++) {
            server.list("/projects/1/issues/" + i + "/notes");
        }

        crawl(params("content", "issues"));

        assertEquals(2, callback.size());
        assertTrue("incident", hasDoc("/issues/3"));
        assertTrue("task", hasDoc("/issues/4"));
    }

    @Test
    public void test_anIssueWithoutItsTypeFails() {
        defaultRoutes();
        server.list("/projects/1/issues", with(issue(1), "issue_type", null));

        fails(params());
        assertFalse("not stored", hasDoc("/issues/1"));
    }

    @Test
    public void test_anItemWithoutADescription() {
        defaultRoutes();
        server.list("/projects/1/issues", with(issue(1), "description", "null"));

        crawl(params("content", "issues"));

        assertEquals("issue comment", doc("/issues/1").get("content"));
    }

    @Test
    public void test_whatABannedUserWroteIsLeftOut() {
        defaultRoutes();
        final String banned = author("spammer", "banned");
        server.list("/projects/1/issues", issue(1), issue(2).replace(author("root", "active"), banned));
        server.list("/projects/1/merge_requests", mergeRequest(1).replace(author("root", "active"), banned));
        server.list("/projects/1/issues/1/notes", note("spam").replace(author("root", "active"), banned), note("ham"));

        crawl(params("content", "issues,merge_requests"));

        assertEquals(1, callback.size());
        assertEquals("description 1\n\nham", doc("/issues/1").get("content"));
    }

    @Test
    public void test_disabledFeaturesAreNotRead() {
        defaultRoutes();
        String disabled = project(1, "group/app", "private");
        for (final String feature : List.of("issues", "repository", "wiki")) {
            disabled = with(disabled, feature + "_access_level", "\"disabled\"");
        }
        projects(disabled);

        crawl(params());

        assertEquals(0, callback.size());
        for (final String path : List.of("/projects/1/issues", "/projects/1/merge_requests", "/projects/1/repository/tree",
                "/projects/1/wikis")) {
            assertEquals(path, 0, server.count(path));
        }
    }

    @Test
    public void test_disabledMergeRequestsKeepTheFiles() {
        defaultRoutes();
        projects(with(project(1, "group/app", "private"), "merge_requests_access_level", "\"disabled\""));

        crawl(params());

        assertFalse("mr", hasDoc("/merge_requests/1"));
        assertTrue("file", hasDoc("/README.md"));
    }

    @Test
    public void test_onlyTheSelectedContentIsRead() {
        defaultRoutes();

        crawl(params("content", "wiki"));

        assertEquals(1, callback.size());
        assertEquals(0, server.count("/projects/1/issues"));
        assertEquals(0, server.count("/projects/1/merge_requests"));
        assertEquals(0, server.count("/projects/1/repository/tree"));
    }

    @Test
    public void test_onlyTextFilesWithAKnownSuffixAreRead() {
        defaultRoutes();
        server.json("/projects/1/repository/tree",
                array(entry("tree", "040000", "docs", "d1"), file("docs/Guide A.MD", "b1"), file("Main.java", "b2"),
                        entry("blob", "120000", "link.md", "b3"), entry("commit", "160000", "sub.md", "b4"), file("big.txt", "b5"),
                        file("binary.txt", "b6")));
        server.json("/projects/1/repository/blobs/b1/raw", "guide");
        server.json("/projects/1/repository/blobs/b5/raw", "0123456789x");
        server.json("/projects/1/repository/blobs/b6/raw", "a\u0000b");

        crawl(params("content", "files", "max_file_size", "10"));

        assertEquals(1, callback.size());
        assertEquals("guide", doc("/-/blob/main/docs/Guide%20A.MD").get("content"));
        for (final String sha : List.of("b2", "b3", "b4")) {
            assertEquals(sha, 0, server.count("/projects/1/repository/blobs/" + sha + "/raw"));
        }
    }

    @Test
    public void test_anEmptyRepositoryIsNotAFailure() {
        defaultRoutes();
        projects(with(project(1, "group/app", "private"), "empty_repo", "true"));

        crawl(params("content", "files"));

        assertEquals(0, callback.size());
        assertEquals(0, server.count("/projects/1/repository/tree"));
    }

    @Test
    public void test_aRepositoryWhoseBranchIsNotToldFails() {
        defaultRoutes();
        // GitLab leaves the branch out for a token which may not read the code
        projects(with(project(1, "group/app", "private"), "default_branch", null));

        assertTrue("says why", fails(params("content", "files")).contains("default_branch"));
        assertEquals(0, callback.size());
    }

    @Test
    public void test_theTreeIsReadPageByPage() {
        defaultRoutes();
        server.on("/projects/1/repository/tree", new GitLabMockServer.Response(200, array(file("a.md", "a1")),
                Map.of("Link", "<https://elsewhere.example.com/x?page_token=tok%2F2&per_page=100>; rel=\"next\"")));
        server.json("/projects/1/repository/tree?page_token=tok%2F2", array(file("b.md", "a1")));

        crawl(params("content", "files"));

        assertEquals(2, callback.size());
    }

    @Test
    public void test_listingsAreReadPageByPage() {
        defaultRoutes();
        server.on("/projects/1/issues", page(1, 2, issue(1)));
        server.on("/projects/1/issues?page=2", page(2, 0, issue(2)));
        server.list("/projects/1/issues/2/notes");

        crawl(params("content", "issues"));

        assertEquals(2, callback.size());
    }

    @Test
    public void test_aListingWithoutPaginationHeadersFails() {
        defaultRoutes();
        server.json("/projects/1/issues", "[]");

        fails(params());
    }

    @Test
    public void test_wikiSlugsKeepTheirDirectories() {
        defaultRoutes();
        server.json("/projects/1/wikis", array(wikiPage("dir/Caf\u00e9 page", "text")));

        crawl(params("content", "wiki"));

        assertEquals(WEB + "/-/wikis/dir/Caf%C3%A9%20page", callback.getDataMaps().get(0).get("url"));
    }

    // ===== permissions =====

    @Test
    public void test_theMinimumRoleDependsOnTheContent() {
        defaultRoutes();
        oneMemberPerLevel();

        crawl(params());

        assertEquals(GUEST_AND_UP, roles("/issues/1"));
        assertEquals(GUEST_AND_UP, roles("/home"));
        assertEquals(REPORTER_AND_UP, roles("/merge_requests/1"));
        assertEquals(REPORTER_AND_UP, roles("/README.md"));
    }

    @Test
    public void test_theSameMinimumAppliesToPublicAndInternalProjects() {
        for (final String visibility : List.of("public", "internal")) {
            defaultRoutes();
            projects(project(1, "group/app", visibility));
            oneMemberPerLevel();

            crawl(params());

            assertEquals(GUEST_AND_UP, roles("/issues/1"));
            assertEquals(REPORTER_AND_UP, roles("/merge_requests/1"));
            assertEquals(REPORTER_AND_UP, roles("/README.md"));
        }
    }

    @Test
    public void test_usersWhoCannotUseGitLabAreLeftOut() {
        defaultRoutes();
        final LocalDate today = LocalDate.now(ZoneOffset.UTC);
        members(member(1, "active", 30), with(member(2, "blocked", 30), "state", "\"blocked\""),
                with(member(3, "deactivated", 30), "state", "\"deactivated\""), with(member(4, "locked", 30), "locked", "true"),
                with(member(5, "expired", 30), "expires_at", "\"" + today + "\""),
                with(member(6, "later", 30), "expires_at", "\"" + today.plusDays(1) + "\""),
                with(member(7, "awaiting", 30), "membership_state", "\"awaiting\""), with(member(8, "nostate", 30), "state", null));

        crawl(params("content", "issues"));

        assertEquals(List.of("1active", "1later", "Rconfig"), roles("/issues/1"));
    }

    @Test
    public void test_aMemberWithoutAccessToTheProjectIsLeftOut() {
        defaultRoutes();
        server.list("/projects/1/members/all", member(1, "alice", 30), member(2, "bob", 30));
        server.list("/projects/1/users", user(1, "alice"), user(3, "carol"));

        crawl(params("content", "issues"));

        assertEquals(List.of("1alice", "Rconfig"), roles("/issues/1"));
    }

    @Test
    public void test_aMemberWithoutAnAccessLevelFails() {
        defaultRoutes();
        members(with(member(1, "alice", 30), "access_level", null));

        fails(params());
        assertEquals(0, callback.size());
    }

    @Test
    public void test_aContentNobodyMayReadIsNotRead() {
        defaultRoutes();
        members(member(1, "gary", 10));

        crawl(params());

        assertEquals(2, callback.size());
        assertEquals(0, server.count("/projects/1/merge_requests"));
        assertEquals(0, server.count("/projects/1/repository/tree"));
    }

    @Test
    public void test_aUserNamedLikeTheGuestRoleIsLeftOut() {
        defaultRoutes();
        // "guest" is how Fess names anonymous searchers
        members(member(1, "guest", 30), member(2, "alice", 30), member(3, "dom\\\\root", 30));

        crawl(params("content", "issues"));

        assertEquals(List.of("1alice", "Rconfig"), roles("/issues/1"));
    }

    @Test
    public void test_userNameEmail() {
        defaultRoutes();
        members(member(1, "alice", 30), member(2, "unconfirmed", 30), member(3, "noemail", 30), member(4, "notlisted", 30));
        server.list("/users", adminUser(1, "alice"), with(adminUser(2, "unconfirmed"), "confirmed_at", "null"),
                with(adminUser(3, "noemail"), "email", "\"\""));

        crawl(params("user_name", "email", "content", "issues"));

        assertEquals(List.of("1alice@Example.com", "Rconfig"), roles("/issues/1"));
    }

    @Test
    public void test_namesKeepTheirCase() {
        defaultRoutes();
        members(member(1, "Alice", 30));
        server.list("/users", with(adminUser(1, "alice"), "email", "\"Alice.Smith@Example.com\""));

        crawl(params("content", "issues"));
        assertEquals(List.of("1Alice", "Rconfig"), roles("/issues/1"));

        callback.clear();
        crawl(params("user_name", "email", "content", "issues"));
        assertEquals(List.of("1Alice.Smith@Example.com", "Rconfig"), roles("/issues/1"));
    }

    @Test
    public void test_userNameEmailNeedsAnAdministratorsToken() {
        defaultRoutes();
        server.list("/users", user(11, "alice"));

        assertTrue("says why", fails(params("user_name", "email")).contains("administrator"));
        assertEquals(0, callback.size());
    }

    @Test
    public void test_userNameIsRequired() {
        defaultRoutes();

        assertTrue("empty", fails(params("user_name", "")).contains("user_name"));
        assertTrue("unknown", fails(params("user_name", "login")).contains("user_name"));
        assertEquals(0, server.requests().size());
    }

    @Test
    public void test_defaultPermissionsAreAddedToEveryDocument() {
        defaultRoutes();

        crawl(params("default_permissions", "{group}audit"));

        for (final Map<String, Object> dataMap : callback.getDataMaps()) {
            assertEquals(List.of("1alice", "2audit", "Rconfig"),
                    ((List<?>) dataMap.get(ROLE)).stream().map(String::valueOf).sorted().toList());
        }
    }

    @Test
    public void test_guestCannotBeGrantedToEveryInternalProject() {
        defaultRoutes();

        assertTrue("internal", fails(params("internal_permissions", "{role}guest")).contains("internal_permissions"));
        assertTrue("not a permission", fails(params("public_permissions", "{role}")).contains("public_permissions"));
        assertEquals(0, callback.size());
    }

    @Test
    public void test_publicAndInternalPermissionsAreOptIn() {
        for (final String visibility : List.of("public", "internal", "private")) {
            defaultRoutes();
            projects(project(1, "group/app", visibility));

            crawl(params());

            assertEquals(List.of("1alice", "Rconfig"), roles("/issues/1"));
        }
    }

    @Test
    public void test_publicPermissionsReachPublicProjectsOnly() {
        for (final String visibility : List.of("public", "internal", "private")) {
            defaultRoutes();
            projects(project(1, "group/app", visibility));

            crawl(params("public_permissions", "{role}guest", "internal_permissions", "{group}staff"));

            final List<String> expected = switch (visibility) {
            case "public" -> List.of("1alice", "Rconfig", "Rguest");
            case "internal" -> List.of("1alice", "2staff", "Rconfig");
            default -> List.of("1alice", "Rconfig");
            };
            for (final String url : List.of("/issues/1", "/merge_requests/1", "/README.md", "/home")) {
                assertEquals(visibility + url, expected, roles(url));
            }
        }
    }

    @Test
    public void test_aFeatureForMembersOnlyGetsNoPublicPermissions() {
        for (final String feature : List.of("issues", "merge_requests", "repository", "wiki")) {
            defaultRoutes();
            projects(with(project(1, "group/app", "public"), feature + "_access_level", "\"private\""));

            crawl(params("public_permissions", "{role}guest"));

            assertEquals(feature, "issues".equals(feature), !roles("/issues/1").contains("Rguest"));
            assertEquals(feature, "wiki".equals(feature), !roles("/home").contains("Rguest"));
            assertEquals(feature, "repository".equals(feature), !roles("/README.md").contains("Rguest"));
            assertEquals(feature, "repository".equals(feature) || "merge_requests".equals(feature),
                    !roles("/merge_requests/1").contains("Rguest"));
        }
    }

    @Test
    public void test_aPublicProjectWithoutMembersIsStillFoundThroughTheOptIn() {
        defaultRoutes();
        projects(project(1, "group/app", "public"));
        members();

        crawl(params("public_permissions", "{role}guest"));

        assertEquals(List.of("Rconfig", "Rguest"), roles("/README.md"));
    }

    @Test
    public void test_unknownVisibilityOrFeatureFails() {
        final String project = project(1, "group/app", "private");
        for (final String bad : List.of(with(project, "visibility", "\"secret\""), with(project, "visibility", null),
                with(project, "wiki_access_level", "\"public\""), with(project, "issues_access_level", null))) {
            defaultRoutes();
            projects(bad);

            assertTrue("names the project", fails(params()).contains("group/app"));
            assertEquals(0, callback.size());
        }
    }

    @Test
    public void test_issuesTheTokenMayNotReadFailTheCrawl() {
        // GitLab lists no issues, without an error, to a token which may not read them
        defaultRoutes();
        projects(with(project(1, "group/app", "internal"), "open_issues_count", null));

        assertTrue("names the project", fails(params()).contains("group/app"));
        assertEquals(0, callback.size());
    }

    @Test
    public void test_aProjectWithIssuesDisabledHasNoIssueCount() {
        defaultRoutes();
        projects(with(with(project(1, "group/app", "private"), "open_issues_count", null), "issues_access_level", "\"disabled\""));

        crawl(params());

        assertTrue(callback.size() > 0);
        assertEquals(0, server.count("/projects/1/issues"));
    }

    @Test
    public void test_withoutARoleReferenceOnlyThePermissionsFieldApplies() {
        defaultRoutes();
        projects(project(1, "group/app", "public"));
        // a guest may read neither the files nor the merge requests
        members(member(1, "gary", 10));

        crawl(params("user_name", "", "default_permissions", "{group}audit", "public_permissions", "{role}guest"), null, "Rconfig");

        assertEquals(4, callback.size());
        for (final String url : List.of("/issues/1", "/merge_requests/1", "/README.md", "/home")) {
            assertEquals(url, List.of("Rconfig"), roles(url));
        }
        assertEquals(0, server.count("/users"));
        assertEquals(0, server.count("/projects/1/members/all"));
        assertEquals(0, server.count("/projects/1/users"));
    }

    @Test
    public void test_thereIsNoSwitchBesideTheScript() {
        defaultRoutes();

        crawl(params("permission_sync", "false", "content", "issues"));

        assertEquals(List.of("1alice", "Rconfig"), roles("/issues/1"));
    }

    @Test
    public void test_guestInDefaultPermissionsIsWarnedAbout() {
        defaultRoutes();

        final List<String> warnings = warnings(() -> crawl(params("default_permissions", "{role}guest")));

        assertEquals(List.of("1alice", "Rconfig", "Rguest"), roles("/issues/1"));
        assertEquals(warnings.toString(), 1, guestWarnings(warnings));
    }

    @Test
    public void test_guestInThePermissionsFieldIsWarnedAboutOncePerCrawl() {
        defaultRoutes();

        final List<String> warnings = warnings(() -> crawl(params(), "gitlab.roles", "Rguest"));

        assertEquals(List.of("1alice", "Rguest"), roles("/issues/1"));
        assertEquals(warnings.toString(), 1, guestWarnings(warnings));
    }

    @Test
    public void test_noGuestWarningForPublicPermissionsOrWithoutARoleReference() {
        defaultRoutes();
        projects(project(1, "group/app", "public"));

        final List<String> warnings = warnings(() -> {
            crawl(params("public_permissions", "{role}guest"));
            crawl(params("default_permissions", "{role}guest"), null, "Rguest");
        });

        assertEquals(warnings.toString(), 0, guestWarnings(warnings));
    }

    private List<String> warnings(final Runnable runnable) {
        final TestLogAppender appender = TestLogAppender.attachTo(GitLabDataStore.class);
        try {
            runnable.run();
            return appender.warnings();
        } finally {
            appender.detach();
        }
    }

    private static long guestWarnings(final List<String> warnings) {
        return warnings.stream().filter(message -> message.contains("guest role")).count();
    }

    // ===== scope =====

    @Test
    public void test_onlyNamedProjectsAreRead() {
        defaultRoutes();
        server.json("/projects/group%2Fsub%2Fapp", project(1, "group/sub/app", "private"));

        crawl(params("projects", "group/sub/app", "content", "wiki"));

        assertEquals(1, callback.size());
        assertEquals(0, server.count("/projects"));
    }

    @Test
    public void test_aNamedProjectWhichCannotBeReadFails() {
        defaultRoutes();
        server.json("/projects/group%2Fapp", project(1, "group/app", "private"));

        final String message = fails(params("projects", "group/gone,group/app"));

        assertTrue(message, message.contains("group/gone"));
        assertEquals(4, callback.size());
        assertEquals(List.of(server.url() + "/group/gone"), failures);
    }

    @Test
    public void test_noProjectAtAllFails() {
        defaultRoutes();
        projects();

        fails(params());
    }

    @Test
    public void test_settingsAreChecked() {
        assertTrue("url", fails(params("url", "ftp://example.com")).contains("url"));
        assertTrue("url", fails(params("url", "")).contains("url"));
        assertTrue("token", fails(params("token", "")).contains("token"));
        assertTrue("content", fails(params("content", "issues,snippets")).contains("content"));
        assertTrue("projects", fails(params("projects", "group/../x")).contains("projects"));
        assertTrue("projects", fails(params("projects", "app")).contains("projects"));
        assertTrue("size", fails(params("max_file_size", "1MB")).contains("max_file_size"));
        assertEquals(0, server.requests().size());
    }

    // ===== failures =====

    @Test
    public void test_aFailedProjectFailsTheCrawlAfterTheOthers() {
        defaultRoutes();
        projects(project(2, "group/broken", "private"), project(1, "group/app", "private"));
        server.on("/projects/2/members/all", status(403, Map.of()));

        final String message = fails(params());

        assertTrue(message, message.contains("group/broken"));
        assertFalse(message, message.contains(TOKEN));
        assertEquals(4, callback.size());
        assertEquals(List.of("https://gitlab.example.com/group/broken"), failures);
        assertEquals(0, server.count("/projects/2/issues"));
    }

    @Test
    public void test_anythingWhichCannotBeReadFailsTheCrawl() {
        for (final String path : List.of("/projects/1/members/all", "/projects/1/users", "/projects/1/issues", "/projects/1/issues/1/notes",
                "/projects/1/merge_requests", "/projects/1/merge_requests/1/notes", "/projects/1/repository/tree",
                "/projects/1/repository/blobs/a1/raw", "/projects/1/wikis")) {
            defaultRoutes();
            server.on(path, status(404, Map.of()));

            assertTrue(path, fails(params()).contains("group/app"));
        }
    }

    @Test
    public void test_aResponseWhichIsNotAListFails() {
        for (final String path : List.of("/projects/1/repository/tree", "/projects/1/wikis")) {
            defaultRoutes();
            server.json(path, "{}");

            fails(params());
        }
        defaultRoutes();
        server.on("/projects/1/issues", new GitLabMockServer.Response(200, "{}", Map.of("X-Page", "1", "X-Next-Page", "")));
        fails(params());
    }

    @Test
    public void test_aScriptFailureFailsTheCrawl() {
        defaultRoutes();

        final DataStoreException e = Assertions.assertThrows(DataStoreException.class,
                () -> dataStore.storeData(new DataConfig(), callback, params(), Map.of("url", "boom"), new HashMap<>()));

        assertTrue(e.getMessage(), e.getMessage().contains("could not be indexed"));
    }

    @Test
    public void test_anIndexingFailureFailsTheCrawl() {
        defaultRoutes();
        callback.failWith(new IllegalStateException("bulk rejected"));

        assertTrue("unindexed", fails(params()).contains("could not be indexed"));
    }

    @Test
    public void test_aStoppedCrawlFails() {
        defaultRoutes();
        dataStore.stop();

        fails(params());
        assertEquals(0, callback.size());
    }

    // ===== requests =====

    @Test
    public void test_rateLimitsAndServerErrorsAreRetried() {
        defaultRoutes();
        server.on("/projects/1/wikis", status(500, Map.of()), status(429, Map.of("Retry-After", "7")),
                ok(array(wikiPage("home", "wiki text"))));

        crawl(params("content", "wiki"));

        assertEquals(1, callback.size());
        assertEquals(List.of(1000L, 7000L), sleeps);
    }

    @Test
    public void test_retriesAreBounded() {
        defaultRoutes();
        server.on("/projects/1/wikis", status(429, Map.of("Retry-After", "1")));

        fails(params("max_retry_count", "2"));
        assertEquals(3, server.count("/projects/1/wikis"));
    }

    @Test
    public void test_redirectsAreNotFollowed() {
        defaultRoutes();
        server.on("/projects", status(302, Map.of("Location", server.url() + "/elsewhere")));

        assertTrue("status", fails(params()).contains("302"));
        assertEquals(0, server.count("/elsewhere"));
    }

    // ===== keep_expires_docs =====

    @Test
    public void test_keepExpiresDocsIsOffWhileTheRolesAreUsed() {
        assertEquals("false", keepExpiresDocs("user_name=username", "role=gitlab.roles"));
        assertNull("no reference", keepExpiresDocs("user_name=username", "url=gitlab.url"));
        assertNull("no script", keepExpiresDocs("user_name=username", ""));
        assertEquals("true", keepExpiresDocs("keep_expires_docs=true", "role=gitlab.roles"));
    }

    private String keepExpiresDocs(final String handlerParameter, final String handlerScript) {
        final DataConfig dataConfig = new DataConfig();
        dataConfig.setHandlerParameter(handlerParameter);
        dataConfig.setHandlerScript(handlerScript);
        dataConfig.setBoost(1.0f);
        final GitLabDataStore store = new GitLabDataStore() {
            @Override
            protected void storeData(final DataConfig config, final IndexUpdateCallback callback, final DataStoreParams paramMap,
                    final Map<String, String> scriptMap, final Map<String, Object> defaultDataMap) {
                // only the parameters are of interest
            }
        };
        final DataStoreParams initParamMap = new DataStoreParams();
        store.store(dataConfig, callback, initParamMap);
        return initParamMap.getAsString("keep_expires_docs");
    }
}
