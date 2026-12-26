GitLab Data Store for Fess
[![Java CI with Maven](https://github.com/codelibs/fess-ds-gitlab/actions/workflows/maven.yml/badge.svg)](https://github.com/codelibs/fess-ds-gitlab/actions/workflows/maven.yml)
==========================

> **Experimental.** This plugin is new, and its parameters and behaviour may change. Try it, and if
> something does not work as you expect, please report it in
> [Issues](https://github.com/codelibs/fess-ds-gitlab/issues).

## Overview

GitLab Data Store is an extension for Fess Data Store Crawling. It indexes the issues, merge
requests, comments, text files of the default branch and project wiki pages of a self-managed GitLab,
and can limit each document to the project members who may read it.

It needs Fess 15.11 or later: an older Fess removes the documents of earlier crawls when a crawl
fails. It is tested with GitLab CE 19.7.

## Installation

There is no released version yet. Build the jar with `mvn package`, place it in
`$FESS_HOME/app/WEB-INF/plugin` (`/usr/share/fess/app/WEB-INF/plugin` for a package install) and
restart Fess.

## Crawling Setting

Create an access token with the `read_api` scope. Use the token of an **administrator**: only that
one returns the email addresses of users. Where Admin Mode is on, the token also needs the
`admin_mode` scope. **The token can read everything its owner can.**

Without `user_name=email` another account works if it is **at least Reporter on every crawled
project**; name those projects in `projects`. A crawl fails when the token may not read the issues of
a project, for which GitLab would answer with an empty list instead of an error.

Create the configuration under Crawler > Data Store, with `GitLabDataStore` as the handler name.

Parameter:

```
url=https://gitlab.example.com
token=<access token>
user_name=username
```

Script:

```
url=gitlab.url
title=gitlab.title
content=gitlab.content
digest=gitlab.content
last_modified=gitlab.updated
role=gitlab.roles
```

`updated` is empty for files and wiki pages: the listings which are read do not report it.

### Script fields

| Field | Description |
| --- | --- |
| `gitlab.type` | `issue`, `merge_request`, `file` or `wiki`. |
| `gitlab.project` | The full path of the project. |
| `gitlab.url` | The page on GitLab. |
| `gitlab.title` | The title, or the path of a file. |
| `gitlab.content` | The description followed by the comments, the file, or the wiki text. |
| `gitlab.path` | Files. |
| `gitlab.number`, `gitlab.author`, `gitlab.labels`, `gitlab.state`, `gitlab.created`, `gitlab.updated` | Issues and merge requests. |
| `gitlab.roles` | The roles of those who may read the document; see [Permissions](#permissions). |

## Parameters

| Parameter | Description | Default |
| --- | --- | --- |
| `url` | The URL of GitLab, with its sub path if it has one. | |
| `token` | The access token. | |
| `projects` | Comma-separated full paths such as `group/subgroup/project`. Empty means every project the token lists. | |
| `content` | Any of `issues`, `merge_requests`, `files`, `wiki`. | all of them |
| `file_suffixes` | Comma-separated suffixes of the files to index, ignoring case. | `.md,.markdown,.txt,.rst,.adoc` |
| `max_file_size` | Largest file to index, in bytes. | `10485760` |
| `user_name` | What a Fess user is called: `username` or `email`. Required when a script uses `gitlab.roles`. | |
| `default_permissions` | Permissions such as `{role}admin`, added to `gitlab.roles`. | |
| `public_permissions` | Permissions added to `gitlab.roles` for what everyone may see of public projects, such as `{role}guest`. | |
| `internal_permissions` | Permissions added to `gitlab.roles` for what every signed-in user may see of internal projects, such as `{group}staff`. | |
| `max_retry_count` | Retries of a failed request. | `3` |
| `connection_timeout`, `read_timeout` | Milliseconds. | `10000`, `30000` |

`token` is not visible to scripts, and Fess encrypts it.

## What is indexed

- One document for each issue, incident and task: description and comments.
- One document for each merge request: description and comments.
- One document for each file of the default branch with a suffix in `file_suffixes`. Files are read
  as UTF-8.
- One document for each page of a project wiki, as written.
- **Not indexed:** confidential issues, internal notes, system notes ("changed the title"), and what
  banned users wrote.

Features which are turned off in a project are not read. Archived projects are indexed.

## Permissions

The plugin offers who may read a document as `gitlab.roles`, and the script decides whether to use
it:

```
role=gitlab.roles
```

`gitlab.roles` holds:

- the users who are members of the project of the document, directly, through a group or through an
  invited group, and whose role there is high enough;
- `default_permissions`;
- the **Permissions** field of the data config;
- `public_permissions` or `internal_permissions`, for a public or internal project.

There are no group roles.

**Remove `{role}guest` from the Permissions field.** A new data config has it by default, and it is
added to `gitlab.roles` like the rest of the field, so private content is searchable by everyone until
it is removed. A crawl logs a warning when the field or `default_permissions` holds a guest role.

Without a script value which refers to `gitlab.roles`, a document has just the **Permissions** field:
no member is looked up, `user_name` is not needed, and `default_permissions`, `public_permissions` and
`internal_permissions` have no effect.

| Document | Members who get a role |
| --- | --- |
| Issue, wiki page | Guest and higher |
| Merge request, file | Reporter and higher |

These are the same for private, internal and public projects. Users who are blocked, deactivated,
banned or locked get no role, nor do memberships which expire today or earlier.

A kind of content for which there is no member, and no permission from the parameters, is not indexed
while `gitlab.roles` is used, whatever the **Permissions** field holds.

`user_name` says which name of a GitLab user matches the name Fess knows:

| `user_name` | Name | Notes |
| --- | --- | --- |
| `email` | The primary email address of the account | Needs the token of an administrator. Accounts which are not confirmed get no role. Check that your GitLab makes people confirm their address. |
| `username` | The GitLab username | Only where the accounts of GitLab and Fess come from the same directory. Where people choose their own username, it can equal the name of another person in Fess. |

The role is made from the name as GitLab gives it, so it has to match the name Fess knows, case
included. A user whose name is the guest user of Fess (`guest`) or contains a backslash gets no role.

### Public and internal projects

Without `public_permissions` and `internal_permissions`, `gitlab.roles` names no one else for public
and internal projects than for private ones. Setting them is your statement about who those are:

- `public_permissions` is added to the documents of public projects. With `{role}guest` anonymous
  searches find them; check that your GitLab really shows public projects to people who are not
  signed in.
- `internal_permissions` is added to the documents of internal projects. **Do not give it a
  permission which external users of GitLab have**: they may not see internal projects. The guest
  role is refused.

Neither is added for a feature which is set to "Only project members".

`{role}guest` reaches anonymous searches only: a signed-in Fess user does not have the guest role. To
show public projects to signed-in users as well, add a permission they all have, such as
`{role}guest,{group}staff`.

## Failures and revocation

Every crawl reads everything. When a project, a listing, a permission lookup, an item or a file
cannot be read, or a document cannot be indexed, the crawl fails, so Fess keeps the documents of the
previous crawls. The crawler job still ends as `ok`; see the failure URLs and the crawler log.
Requests answered with 429 or 5xx are repeated, after the time `Retry-After` names.

When a script uses `gitlab.roles`, `keep_expires_docs=false` is set unless the data config sets it, so a
crawl which succeeds removes the documents which were not read, including those with the roles of a
user whose access was revoked. **While crawls fail, those documents stay searchable until they
expire** (the cleanup period, 3 days by default), so watch the failure URLs.

## Limitations

Permissions:

- **Restrictions which GitLab checks on each request are not applied**: IP address restrictions,
  external authorization, SAML single sign-on enforcement for a group, required two-factor
  authentication and terms of service. A member whom these keep out of GitLab still finds the
  documents. Do not index projects where this matters.
- A change of members, visibility or features takes effect with the next crawl which succeeds.
- Found by fewer people than in GitLab:
  - Administrators and auditors who are not members. Use `default_permissions`.
  - Guests of public and internal projects, and Planners, for merge requests and files.
  - Non-members of public and internal projects, unless the permissions above name them.
  - With a token which is not an administrator's, members of invited private groups which its owner
    cannot see.
  - Members who have access only through a custom role which adds it to a lower base role.

Content:

- Group wikis, epics, snippets, commit comments, releases, attachments, pipelines, job logs, service
  desk tickets, test cases, other branches, symbolic links and submodules are not indexed. A file
  kept in Git LFS is indexed as its pointer.
- No incremental crawl. Each issue, merge request and file takes at least one request.
- An item deleted while its project is being read can make the crawl fail, or make another item be
  skipped until the next crawl.
