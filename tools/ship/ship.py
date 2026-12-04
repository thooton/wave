#!/usr/bin/env python3
"""Check that a Wave worker's changes are committed, pushed, green and published.

`ship check` inspects the sibling Wave checkouts in a worker's folder. It finds
the commits the worker made from each checkout's reflog, then reports, per
repository: uncommitted work, unpushed commits, the master CI result for the
worker's newest pushed commit, and, for every package those commits changed,
whether its version has an immutable release and is in its catalog. A push is
not publication: a package counts as published only when its catalog lists
the new version. Any gap is a blocker unless the task explicitly said not to
publish (`--hold REASON`). The exit status is 0 only when nothing blocks.

`ship audit` checks every public package in local checkouts (CI uses it):
each master version must be released and in the default catalog.
"""
import argparse
import base64
import fnmatch
import json
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

OWNER = 'thooton'
REPOS = ('wave', 'wave_packages', 'wave_private_packages', 'wave_repository')
PUBLIC = {'wave', 'wave_packages', 'wave_repository'}
CATALOG = 'wave_repository'
BUILD_FILES = ['common/', 'gradle/', 'signing/', 'build.gradle', 'settings.gradle',
               'gradle.properties', 'gradlew', 'gradlew.bat']
# Reflog actions that record a commit this checkout made (a fast-forward, reset or
# rebase start only moves to commits that already existed).
OWN_ACTION = re.compile(r'^(commit( \((amend|initial|merge)\))?|cherry-pick|revert'
                        r'|.*\((pick|reword|edit|squash|fixup|continue)\))$')
GOOD_CONCLUSIONS = {'success', 'skipped', 'neutral'}
# Repository-wide audits, not the commit's own checks: reported, never blocking.
AUDIT_WORKFLOWS = {'Catalog freshness'}
PRIVATE_ASSET = re.compile(r'(api\.github\.com/repos|github\.com)/thooton/wave_private_packages/releases/'
                           r'(assets/\d|download/[^/\s]+/)')
TEST_FILE = re.compile(r'(^|/)src/test/|(^|/)test_[^/]+\.py$|_test\.go$|(Test|Tests)\.java$')
# Stock XP3800 firmware APKs pinned in wave_packages as documented mod build inputs.
ALLOWED_PUBLIC_APKS = {'wave_packages': ('mods/firmware/',)}
VERSION_NAME = re.compile(r'^\s*versionName\s*[= ]\s*["\']([^"\']+)["\']', re.M)


class Git:
    """Read-only access to one checkout; `rev` trees are read without checking out."""

    def __init__(self, root):
        self.root = Path(root)

    def run(self, *args, check=True):
        result = subprocess.run(['git', *args], cwd=self.root, text=True,
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        if check and result.returncode:
            raise RuntimeError(f'git {" ".join(args)}: {result.stderr.strip()}')
        return result.stdout if result.returncode == 0 else None

    def files(self, rev):
        out = self.run('ls-tree', '-r', '--name-only', rev, check=False)
        return out.splitlines() if out else []

    def show(self, rev, path):
        return self.run('show', f'{rev}:{path}', check=False)

    def has(self, rev):
        return self.run('rev-parse', '-q', '--verify', rev + '^{commit}', check=False) is not None

    def tags(self):
        out = self.run('tag', '--list', check=False)
        return set(out.split()) if out else set()


class Package:
    def __init__(self, repo, name, path, version, tag, catalog_repo, catalog_path, scope,
                 private=False, kind='apk'):
        self.repo, self.name, self.path, self.version, self.tag = repo, name, path, version, tag
        self.catalog_repo, self.catalog_path, self.scope = catalog_repo, catalog_path, scope
        self.private, self.kind = private, kind

    def touches(self, path):
        if path.endswith('.md') or '/mockups/' in path or path == 'gradle/retired-apps.txt':
            return False
        return any(path == s or (s.endswith('/') and path.startswith(s)) for s in self.scope)


def gradle_version(text):
    match = VERSION_NAME.search(text or '')
    return match[1] if match else None


def prop_version(text):
    props = dict(line.split('=', 1) for line in (text or '').splitlines() if '=' in line)
    return props.get('version')


def section_of(git, rev, meta):
    try:
        return json.loads(git.show(rev, meta) or '{}').get('section')
    except ValueError:
        return None


def inventory(repo, git, rev):
    """The packages a build repository's tree at `rev` publishes."""
    files = git.files(rev)
    packages = []
    if repo == 'wave_packages':
        retired = {line.strip() for line in (git.show(rev, 'gradle/retired-apps.txt') or '').splitlines()
                   if line.strip() and not line.startswith('#')}
        for meta in sorted(fnmatch.filter(files, '*/wave/package.json')):
            parts = meta.split('/')
            if len(parts) == 3 and parts[0] not in retired:
                path = parts[0]
                gradles = [f for f in files if f.startswith(path + '/') and f.endswith('build.gradle')
                           and '/build/' not in f]
                version = next(filter(None, (gradle_version(git.show(rev, f)) for f in sorted(gradles))), None)
                packages.append(Package(repo, path, path, version, f'{path}-{version}', CATALOG,
                                        f'{section_of(git, rev, meta)}/{path}/package.json',
                                        [path + '/'] + BUILD_FILES))
            elif len(parts) == 4 and parts[0] == 'mods':
                path, name = 'mods/' + parts[1], parts[1] + '-improved'
                version = prop_version(git.show(rev, f'{path}/module/module.prop'))
                packages.append(Package(repo, name, path, version, f'{name}-{version}', CATALOG,
                                        f'{section_of(git, rev, meta)}/{name}/package.json',
                                        [path + '/', 'mods/firmware/', 'mods/tools/'], kind='mod'))
    elif repo == 'wave' and 'app/wave/package.json' in files:
        version = gradle_version(git.show(rev, 'app/app/build.gradle'))
        packages.append(Package(repo, 'wave', 'app', version, f'wave-{version}', CATALOG,
                                # Wave's build publishes it with `section: tools`.
                                f'{section_of(git, rev, "app/wave/package.json") or "tools"}/wave/package.json',
                                ['app/'] + BUILD_FILES))
    elif repo == 'wave_private_packages':
        for meta in sorted(fnmatch.filter(files, '*/android/wave/package.json')):
            app = meta.split('/')[0]
            if app == 'applications' or meta.count('/') != 3:
                continue
            version = gradle_version(git.show(rev, f'{app}/android/app/build.gradle'))
            packages.append(Package(repo, app, app, version, f'{app}-{version}', repo,
                                    f'applications/{app}/package.json', [app + '/'] + BUILD_FILES,
                                    private=True))
    return packages


def version_key(version):
    try:
        return tuple(int(part) for part in version.split('.'))
    except (AttributeError, ValueError):
        return ()


class GitHub:
    """Repository-scoped REST reads through `oak gh api` (or `gh api`)."""

    def __init__(self, command=None):
        self.command = command

    @classmethod
    def detect(cls):
        if shutil.which('oak'):
            return cls(['oak', 'gh', 'api'])
        if shutil.which('gh'):
            return cls(['gh', 'api'])
        return cls(None)

    def get(self, path):
        """The decoded JSON, None for 404, or raise for anything else."""
        if not self.command:
            raise RuntimeError('no `oak gh` or `gh` for GitHub reads')
        result = subprocess.run([*self.command, path], text=True,
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        if result.returncode:
            if 'Not Found' in result.stdout + result.stderr or 'HTTP 404' in result.stderr:
                return None
            raise RuntimeError(f'GitHub read {path} failed: {(result.stderr or result.stdout).strip()[:200]}')
        return json.loads(result.stdout or 'null')


class Report:
    def __init__(self):
        self.lines, self.blockers, self.held = [], 0, 0
        self.repo_blockers = {}
        self._current_repo = None

    def begin_repo(self, repo, text):
        self._current_repo = repo
        self.repo_blockers.setdefault(repo, 0)
        self.lines.append(text)

    def add(self, state, text):
        if state == 'BLOCKED':
            self.blockers += 1
            if self._current_repo is not None:
                self.repo_blockers[self._current_repo] = self.repo_blockers.get(self._current_repo, 0) + 1
        elif state == 'HELD':
            self.held += 1
        self.lines.append(f'  {state:<7} {text}')

    def head(self, text):
        self._current_repo = None
        self.lines.append(text)


def own_commits(git):
    """Commits this checkout created, newest first, from its HEAD reflog."""
    out = git.run('reflog', '--format=%H%x09%gs', 'HEAD', check=False) or ''
    seen, commits = set(), []
    for line in out.splitlines():
        sha, _, subject = line.partition('\t')
        action = subject.split(':', 1)[0]
        if OWN_ACTION.match(action) and sha not in seen:
            seen.add(sha)
            commits.append(sha)
    return commits


def changed_paths(git, sha, diff_filter=None):
    args = ['diff-tree', '--root', '-r', '-m', '--no-commit-id', '--name-only']
    if diff_filter:
        args.append(f'--diff-filter={diff_filter}')
    args.append(sha)
    out = git.run(*args, check=False)
    return set((out or '').split('\n')) - {''}


def is_ancestor(git, sha, rev):
    return subprocess.run(['git', 'merge-base', '--is-ancestor', sha, rev], cwd=git.root,
                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0


def fetch(git, repo):
    command = ['oak', 'git'] if shutil.which('oak') else ['git']
    for _ in range(3):
        # --force: the legacy `latest` release tag moves on every package build.
        result = subprocess.run([*command, 'fetch', '--quiet', '--tags', '--force', 'origin'], cwd=git.root,
                                text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        if result.returncode == 0:
            return True, ''
    return False, (result.stderr or result.stdout).strip()[:200] or f'exit {result.returncode}'


def superseded(github, git, repo, run, sha):
    """A cancelled run counts if a later master run of its workflow passed on a descendant."""
    data = github.get(f'repos/{OWNER}/{repo}/actions/workflows/{run.get("workflow_id")}/runs'
                      '?branch=master&status=success&per_page=30')
    for later in (data or {}).get('workflow_runs', []):
        head = later.get('head_sha')
        if head and head != sha and git.has(head) and is_ancestor(git, sha, head):
            return later
    return None


def ci_state(github, git, repo, sha):
    """(state, text) for every master workflow run of `sha`."""
    data = github.get(f'repos/{OWNER}/{repo}/actions/runs?head_sha={sha}&branch=master&per_page=100')
    runs = [r for r in (data or {}).get('workflow_runs', []) if r.get('head_branch') == 'master'
            and r.get('name') not in AUDIT_WORKFLOWS]
    if not runs:
        return 'none', 'no master workflow run for this commit'
    latest = {}
    for run in sorted(runs, key=lambda r: (r.get('id') or 0, r.get('run_attempt') or 0)):
        latest[run.get('name')] = run
    for name, run in list(latest.items()):
        if run.get('status') == 'completed' and run.get('conclusion') == 'cancelled':
            later = superseded(github, git, repo, run, sha)
            if later:
                latest[name] = dict(later, name=f'{name} (superseded by {later["head_sha"][:7]})')
    pending = [r for r in latest.values() if r.get('status') != 'completed']
    failed = [r for r in latest.values() if r.get('status') == 'completed'
              and r.get('conclusion') not in GOOD_CONCLUSIONS]
    names = ', '.join(sorted(f'{r["name"]}={r.get("conclusion") or r.get("status")}' for r in latest.values()))
    if failed:
        return 'failed', names + ' ' + ' '.join(r.get('html_url', '') for r in failed)
    if pending:
        return 'pending', names
    return 'success', names


def release_state(github, git, package):
    """'released', 'missing' or 'unknown: why'."""
    if package.repo != 'wave_private_packages' or github.command:
        try:
            release = github.get(f'repos/{OWNER}/{package.repo}/releases/tags/{package.tag}')
        except RuntimeError as error:
            if package.tag in git.tags():
                return 'unknown: tag exists, but its assets could not be read: ' + str(error)
            return 'unknown: ' + str(error)
        if release is None:
            return 'missing'
        if release.get('draft') or not any(a.get('size', 0) > 0 for a in release.get('assets', [])):
            return 'unknown: release has no published asset'
        return 'released'
    return 'released' if package.tag in git.tags() else 'missing'


def catalog_entry(checkouts, github, package):
    """The catalog's package.json for `package` on its master, or None."""
    git = checkouts.get(package.catalog_repo)
    if git and git.has('origin/master'):
        text = git.show('origin/master', package.catalog_path)
    else:
        data = github.get(f'repos/{OWNER}/{package.catalog_repo}/contents/{package.catalog_path}?ref=master')
        text = base64.b64decode(data['content']).decode() if data else None
    try:
        return json.loads(text) if text else None
    except ValueError:
        return None


def publication(checkouts, github, git, package):
    """(state, text) for one package's current version."""
    where = 'private catalog' if package.private else 'default catalog'
    label = f'{package.name} {package.version}'
    if not package.version:
        return 'BLOCKED', f'{package.name}: could not read its version'
    try:
        entry = catalog_entry(checkouts, github, package)
    except RuntimeError as error:
        return 'BLOCKED', f'{label}: could not read the {where}: {error}'
    listed = (entry or {}).get('version')
    url = ((entry or {}).get('download') or {}).get('url', '')
    if listed == package.version and (package.private or package.tag in url):
        return 'ok', f'{label} is published in the {where}'
    if listed and version_key(listed) > version_key(package.version):
        return 'BLOCKED', f'{label}: the {where} lists newer {listed}; never lower a version'
    release = release_state(github, git, package)
    if release == 'released':
        if package.private:
            why = (f'released, but the {where} lists {listed or "nothing"}: private CI writes applications/ '
                   'only while the owner has enabled PRIVATE_PUBLISH_ENABLED; get owner authorization '
                   'or report this blocker')
        else:
            why = (f'release {package.tag} exists but the {where} lists {listed or "nothing"}: mirror it with '
                   'Wave publishing (CI publish step or `tools/wavesrc/wavesrc publish`), push wave_repository')
        return 'gap', f'{label}: {why}'
    if release == 'missing':
        if package.private:
            why = (f'no private release yet and the {where} lists {listed or "nothing"}: the private '
                   'publish job runs only when the owner has enabled PRIVATE_PUBLISH_ENABLED; get owner '
                   'authorization or report this blocker')
        else:
            why = (f'no release {package.tag}: wait for the master build to release it, or fix its failure '
                   '(a build change needs a versionName and versionCode bump)')
        return 'gap', f'{label}: {why}'
    return 'BLOCKED', f'{label}: release status {release}'


def private_leaks(repo, git, commits):
    """Public-repo lines that would expose private release assets or binaries."""
    allowed_prefixes = ALLOWED_PUBLIC_APKS.get(repo, ())
    leaks, seen = [], set()
    for sha in commits:
        for path in sorted(changed_paths(git, sha, diff_filter='AM')):
            if re.search(r'\.(apk|aab)$', path) and not any(path.startswith(p) for p in allowed_prefixes):
                key = (sha, 'bin', path)
                if key not in seen:
                    seen.add(key)
                    leaks.append(f'{sha[:7]} commits binary {path}')
        out = git.run('show', '--format=', '--unified=0', '--no-ext-diff', sha, check=False) or ''
        current_path = ''
        for line in out.splitlines():
            if line.startswith('+++ b/'):
                current_path = line[6:]
                continue
            if line.startswith('+++ '):
                current_path = ''
                continue
            if not line.startswith('+') or TEST_FILE.search(current_path):
                continue
            if PRIVATE_ASSET.search(line):
                key = (sha, 'url', current_path)
                if key not in seen:
                    seen.add(key)
                    where = f' in {current_path}' if current_path else ''
                    leaks.append(f'{sha[:7]} adds a private release asset URL{where}')
    return leaks


def check_repo(repo, git, checkouts, github, args, report, fetch_error=''):
    branch = (git.run('branch', '--show-current', check=False) or '').strip() or '(detached)'
    head = (git.run('rev-parse', '--short', 'HEAD', check=False) or '').strip()
    report.begin_repo(repo, f'{repo} ({branch} {head})')
    if fetch_error:
        report.add('BLOCKED', f'fetch failed ({fetch_error}); origin/master may be stale')
    status = git.run('status', '--porcelain', '--untracked-files=normal', check=False) or ''
    dirty = [line[3:] for line in status.splitlines() if line]
    if dirty:
        report.add('BLOCKED', f'{len(dirty)} uncommitted or untracked path(s): {", ".join(dirty[:5])}'
                   + (' …' if len(dirty) > 5 else '') + '; commit them, or delete scratch files')
    if not git.has('origin/master'):
        report.add('BLOCKED', 'no origin/master to compare with')
        return
    if git.run('rev-list', '--count', 'origin/master..HEAD', check=False).strip() != '0':
        count = git.run('rev-list', '--count', 'origin/master..HEAD').strip()
        report.add('BLOCKED', f'{count} commit(s) not on origin/master: rebase on origin/master, rerun checks, '
                   '`oak git push origin HEAD:master` (never force-push)')
    commits = [c for c in own_commits(git) if git.has(c)]
    if args.since:
        base = args.since.get(repo)
        if base:
            out = git.run('rev-list', f'{base}..origin/master', check=False) or ''
            commits = list(dict.fromkeys(commits + out.split()))
    pushed = [c for c in commits if is_ancestor(git, c, 'origin/master')]
    paths = set().union(*(changed_paths(git, c) for c in commits)) if commits else set()
    paths |= set(dirty)
    if not commits and not dirty:
        report.add('ok', 'no changes made from this checkout')
        return
    touched = [p for p in inventory(repo, git, 'origin/master') if any(map(p.touches, paths))]
    if pushed:
        newest = max(pushed, key=lambda c: int(git.run('rev-list', '--count', c).strip()))
        report.add('ok', f'pushed: {len(pushed)} commit(s) on origin/master, newest {newest[:7]}')
        if args.no_ci:
            report.add('BLOCKED', 'CI not checked (--no-ci)')
        else:
            try:
                state, text = ci_state(github, git, repo, newest)
            except RuntimeError as error:
                state, text = 'error', str(error)
            if state == 'success':
                report.add('ok', f'CI on master for {newest[:7]}: {text}')
            elif state == 'none':
                subject = git.run('log', '-1', '--format=%B', newest) or ''
                if '[skip ci]' in subject or '[ci skip]' in subject:
                    report.add('ok', f'CI skipped by [skip ci] on {newest[:7]}')
                elif touched:
                    report.add('BLOCKED', f'{newest[:7]}: {text}; a package changed, so its build must run')
                else:
                    report.add('note', f'{newest[:7]}: {text} (workflow path filters may skip this change; '
                               'if a run should start, wait and rerun)')
            elif state == 'pending':
                report.add('BLOCKED', f'CI still running for {newest[:7]}: {text}; wait, then rerun ship check')
            else:
                report.add('BLOCKED', f'CI {state} for {newest[:7]}: {text}')
    shared = [c for c in commits if c in pushed or is_ancestor(git, c, 'HEAD')]
    if repo in PUBLIC and shared:
        for leak in private_leaks(repo, git, shared):
            report.add('BLOCKED', f'private boundary: {leak}')
    services = sorted({'/'.join(path.split('/')[:2]) for path in paths
                       if path.startswith('services/') and path.count('/') >= 2})
    for service in services:
        report.add('note', f'{service} changed: ship does not check its deployment; verify it as its '
                   'README says and report the result')
    if repo == CATALOG and pushed:
        report.add('ok', 'catalog commits are the publication; Lint source CI above verifies them')
    if not touched:
        if repo != CATALOG:
            report.add('ok', 'no publishable package changed (no release needed)')
        return
    published_ok, non_ok = [], []
    for package in touched:
        try:
            state, text = publication(checkouts, github, git, package)
        except RuntimeError as error:
            state, text = 'BLOCKED', f'{package.name}: {error}'
        if state == 'gap':
            state = 'HELD' if args.hold else 'BLOCKED'
            if args.hold:
                text += f' (held: {args.hold})'
        if state == 'ok':
            published_ok.append((package, text))
        else:
            non_ok.append((state, 'not published: ' + text))
    if len(published_ok) > 5:
        where = 'private catalog' if published_ok[0][0].private else 'default catalog'
        sample = ', '.join(f'{p.name} {p.version}' for p, _ in published_ok[:4])
        report.add('ok', f'published: {len(published_ok)} packages current in the {where} ({sample}, …)')
    else:
        for _, text in published_ok:
            report.add('ok', 'published: ' + text)
    for state, text in non_ok:
        report.add(state, text)


def discover(workspace):
    checkouts = {}
    for repo in REPOS:
        root = Path(workspace, repo)
        if (root / '.git').exists():
            checkouts[repo] = Git(root)
    return checkouts


def current_repo():
    top = subprocess.run(['git', 'rev-parse', '--show-toplevel'], text=True, stdout=subprocess.PIPE,
                         stderr=subprocess.DEVNULL)
    if top.returncode == 0:
        name = Path(top.stdout.strip()).name
        if name in REPOS:
            return name
    return None


def default_workspace():
    here = Path(__file__).resolve()
    candidate = here.parents[3] if len(here.parents) > 3 else Path.cwd()
    top = subprocess.run(['git', 'rev-parse', '--show-toplevel'], text=True, stdout=subprocess.PIPE,
                         stderr=subprocess.DEVNULL)
    if top.returncode == 0 and Path(top.stdout.strip()).name in REPOS:
        return Path(top.stdout.strip()).parent
    return candidate


def check(args, github=None):
    workspace = Path(args.workspace or default_workspace())
    checkouts = discover(workspace)
    here_repo = current_repo()
    selected = list(checkouts.keys())
    if getattr(args, 'here', False):
        if not here_repo or here_repo not in checkouts:
            raise SystemExit('--here must be run inside a Wave repository checkout')
        selected = [here_repo]
    elif getattr(args, 'repo', None):
        unknown = [r for r in args.repo if r not in REPOS]
        if unknown:
            raise SystemExit(f'--repo expects one of {", ".join(REPOS)} (got {", ".join(unknown)})')
        selected = [r for r in dict.fromkeys(args.repo) if r in checkouts]
    report = Report()
    report.head(f'Wave ship check in {workspace}' + (f' (publication held: {args.hold})' if args.hold else ''))
    if not selected:
        report.add('BLOCKED', 'no Wave checkouts (wave, wave_packages, wave_private_packages, wave_repository)')
    # Fetch all checkouts before checking any repo so catalog lookups (wave_repository)
    # always see the latest origin/master instead of stale pre-fetch state.
    fetch_errors = {}
    if not args.no_fetch:
        to_fetch = list(selected)
        if CATALOG in checkouts and CATALOG not in to_fetch and any(r in ('wave', 'wave_packages') for r in selected):
            to_fetch.append(CATALOG)
        for repo in to_fetch:
            ok, error = fetch(checkouts[repo], repo)
            if not ok:
                fetch_errors[repo] = error
    github = github or GitHub.detect()
    for repo in selected:
        try:
            check_repo(repo, checkouts[repo], checkouts, github, args, report, fetch_errors.get(repo, ''))
        except RuntimeError as error:
            report.add('BLOCKED', f'{repo}: {error}')
    if report.blockers:
        blocked_repos = [f'{r} ({n})' for r, n in report.repo_blockers.items() if n]
        where = ' in ' + ', '.join(blocked_repos) if blocked_repos else ''
        result = f'BLOCKED{where}: {report.blockers} blocker(s). Fix them, or report each one as a blocker.'
        if here_repo and here_repo in report.repo_blockers and report.repo_blockers[here_repo] == 0 and len(selected) > 1:
            result += f' ({here_repo} itself is clean; pass --here to check only this repo.)'
    elif report.held:
        result = f'SHIPPED EXCEPT HELD PUBLICATION ({report.held}): {args.hold}'
    else:
        result = 'SHIPPED: everything changed is committed, pushed, green and published (or needs no release).'
    report.head('Result: ' + result)
    print('\n'.join(report.lines))
    return 1 if report.blockers else 0


def audit(args):
    """Every public package on master is released and in the default catalog (local checkouts)."""
    workspace = Path(args.workspace or default_workspace())
    checkouts = discover(workspace)
    missing = [r for r in ('wave', 'wave_packages', CATALOG) if r not in checkouts]
    if missing:
        print('missing checkouts: ' + ', '.join(missing), file=sys.stderr)
        return 2
    github = GitHub(None)
    gaps = 0
    for repo in ('wave', 'wave_packages'):
        git = checkouts[repo]
        rev = 'origin/master' if git.has('origin/master') else 'HEAD'
        for package in inventory(repo, git, rev):
            if package.repo == CATALOG:
                continue
            entry_text = checkouts[CATALOG].show('origin/master' if checkouts[CATALOG].has('origin/master')
                                                 else 'HEAD', package.catalog_path)
            entry = json.loads(entry_text) if entry_text else {}
            listed = entry.get('version')
            if listed == package.version:
                print(f'ok    {package.name} {package.version}')
                continue
            released = package.tag in git.tags()
            gaps += 1
            print(f'GAP   {package.name} {package.version}: catalog lists {listed or "nothing"}; '
                  + ('released, not mirrored' if released else f'no {package.tag} release'))
    print(f'{gaps} unpublished public package version(s)' if gaps else 'catalog is current')
    return 1 if gaps else 0


def parse_since(values):
    since = {}
    for value in values or []:
        repo, sep, rev = value.partition('=')
        if not sep or repo not in REPOS:
            raise SystemExit(f'--since expects REPO=REV with REPO in {", ".join(REPOS)}')
        since[repo] = rev
    return since


def main(argv=None, github=None):
    parser = argparse.ArgumentParser(prog='ship', description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest='command', required=True)
    c = sub.add_parser('check', help="verify this worker's changes are shipped")
    c.add_argument('--workspace', help='folder holding the Wave checkouts (default: next to this one)')
    c.add_argument('--here', action='store_true', help='check only the current repository checkout')
    c.add_argument('--repo', action='append', metavar='NAME',
                   help='check only the named repository checkout(s)')
    c.add_argument('--hold', metavar='REASON',
                   help='the task explicitly said not to publish: report gaps as held, not blocked')
    c.add_argument('--since', action='append', metavar='REPO=REV',
                   help='also count origin/master commits after REV as yours (e.g. after a VM restore)')
    c.add_argument('--no-fetch', action='store_true', help='use the last fetched origin/master')
    c.add_argument('--no-ci', action='store_true', help='skip CI reads (reported as a blocker)')
    a = sub.add_parser('audit', help='every public master version is released and in the catalog')
    a.add_argument('--workspace')
    args = parser.parse_args(argv)
    if args.command == 'check':
        args.since = parse_since(args.since)
        if args.hold is not None and not args.hold.strip():
            raise SystemExit('--hold needs the reason the task gave')
        return check(args, github)
    return audit(args)


if __name__ == '__main__':
    sys.exit(main())
