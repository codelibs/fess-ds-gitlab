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

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codelibs.fess.exception.DataStoreException;
import org.codelibs.fess.helper.SystemHelper;
import org.codelibs.fess.util.ComponentUtil;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Who has access to a project and with which access level. Only members are named: administrators who
 * are not members, and the users GitLab lets see public and internal projects, are not added.
 */
public class GitLabReaders {

    private static final Logger logger = LogManager.getLogger(GitLabReaders.class);

    /** What a GitLab user is called in Fess. */
    public enum UserName {
        /** The username of the user. */
        USERNAME,
        /** The email address of the user. */
        EMAIL
    }

    private final GitLabClient client;

    /** The email address of each user, or {@code null} when users are named by their username. */
    private final Map<Long, String> emails;

    /**
     * Creates a resolver. With {@link UserName#EMAIL} the users are read, which needs the token of an
     * administrator.
     *
     * @param client the client
     * @param userName what a user is called in Fess
     */
    public GitLabReaders(final GitLabClient client, final UserName userName) {
        this.client = client;
        this.emails = userName == UserName.EMAIL ? readEmails(client) : null;
    }

    private static Map<Long, String> readEmails(final GitLabClient client) {
        final Map<Long, String> emails = new HashMap<>();
        client.forEach("/users?active=true", user -> {
            if (!user.has("email")) {
                throw new DataStoreException(
                        "GitLab did not return the email addresses of the users: user_name=email needs the token of an administrator.");
            }
            if (!user.path("confirmed_at").asText("").isEmpty()) {
                emails.put(user.path("id").asLong(), user.path("email").asText(""));
            }
        });
        return emails;
    }

    /**
     * Reads the members of a project.
     *
     * @param projectId the project
     * @return its members
     */
    public Members of(final long projectId) {
        // members/all reports a membership level even for those the project gives no access
        final Set<Long> authorized = new HashSet<>();
        client.forEach("/projects/" + projectId + "/users", user -> authorized.add(user.path("id").asLong()));

        final SystemHelper systemHelper = ComponentUtil.getSystemHelper();
        final List<String> guestRoles = ComponentUtil.getFessConfig().getSearchGuestRoleList();
        final LocalDate today = LocalDate.now(ZoneOffset.UTC);
        final List<Member> members = new ArrayList<>();
        client.forEach("/projects/" + projectId + "/members/all", member -> {
            final JsonNode level = member.path("access_level");
            if (!level.isIntegralNumber()) {
                throw new DataStoreException("GitLab did not return the access level of a member of the project " + projectId + ".");
            }
            final long id = member.path("id").asLong();
            if (!authorized.contains(id) || !isUsable(member, today)) {
                return;
            }
            final String name =
                    (emails == null ? member.path("username").asText("") : emails.getOrDefault(id, "")).trim().toLowerCase(Locale.ROOT);
            // Fess drops everything up to a backslash from such a name, which would name someone else
            final String role = name.isEmpty() || name.contains("\\") ? null : systemHelper.getSearchRoleByUser(name);
            if (role == null || guestRoles.contains(role)) {
                logger.warn("The GitLab user {} has no name which can be a user role and is left out.", id);
            } else {
                members.add(new Member(role, level.asInt()));
            }
        });
        return new Members(members);
    }

    /** Whether the user can use GitLab and the membership is in force. */
    private static boolean isUsable(final JsonNode member, final LocalDate today) {
        if (!"active".equals(member.path("state").asText("")) || member.path("locked").asBoolean(false)
                || !"active".equals(member.path("membership_state").asText("active"))) {
            return false;
        }
        final String expiresAt = member.path("expires_at").asText("");
        try {
            // GitLab removes an expired membership later, with a background job
            return expiresAt.isEmpty() || LocalDate.parse(expiresAt).isAfter(today);
        } catch (final DateTimeParseException e) {
            throw new DataStoreException("GitLab returned an invalid expiry date: " + expiresAt, e);
        }
    }

    private record Member(String role, int accessLevel) {
    }

    /** The members of one project. */
    public static class Members {

        private final List<Member> members;

        private Members(final List<Member> members) {
            this.members = members;
        }

        /**
         * Returns the roles of the members with at least an access level.
         *
         * @param accessLevel the level
         * @return their Fess roles
         */
        public List<String> atLeast(final int accessLevel) {
            return members.stream().filter(member -> member.accessLevel() >= accessLevel).map(Member::role).distinct().toList();
        }
    }
}
