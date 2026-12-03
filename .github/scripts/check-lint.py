#!/usr/bin/env python3
"""Fail when Android lint reported any issue, at any severity.

``lint { warningsAsErrors = true }`` already fails the Gradle build for
error/warning findings, but lint also has an ``information`` severity that does
not fail a build. CI wants a clean report, so this parses the XML reports and
fails on every issue, including informational ones.

``NewerVersionAvailable`` and ``AndroidGradlePluginVersion`` are kept
informational in CI so this script can apply the same release cooldown as
Dependabot: a version published less than ``VERSION_COOLDOWN_DAYS`` days ago is
ignored, because Dependabot is intentionally not proposing it yet.

The same window covers every package, including the Gradle wrapper. It is set
to 12 days to allow for Dependabot's five-day cooldown plus up to seven days
before its next weekly run.

The script also enforces alphabetical key order in the Android string
resources and the web control panel JSON strings, so translation files stay
easy to diff and merge. Pass ``--translations-only`` to run only that check.
"""

import datetime
import email.utils
import functools
import glob
import json
import os
import re
import sys
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET

DEFAULT_VERSION_COOLDOWN_DAYS = 12
COOLDOWN_ISSUE_IDS = frozenset(
    ("NewerVersionAvailable", "AndroidGradlePluginVersion")
)
MAVEN_REPOSITORIES = (
    # Prefer Google's Maven Central mirror for the same reason the Gradle build
    # does: GitHub-hosted runners are rate-limited by Maven Central. The mirror
    # lags new releases, so the real repository stays as a fallback.
    "https://maven-central.storage-download.googleapis.com/maven2",
    "https://repo1.maven.org/maven2",
    "https://dl.google.com/dl/android/maven2",
    "https://plugins.gradle.org/m2",
)
VERSION_MESSAGE = re.compile(
    r"^A newer version of (?P<name>\S+) than (?P<current>\S+) "
    r"is available: (?P<new>\S+)$"
)
TRANSLATION_JSON_GLOB = "app/src/main/assets/ui/strings*.json"
TRANSLATION_XML_GLOBS = (
    "app/src/main/res/values/strings.xml",
    "app/src/main/res/values-*/strings.xml",
)
# Metadata keys are kept first, outside the alphabetical translation entries.
TRANSLATION_METADATA_KEYS = frozenset(("language",))


def _first_sort_problem(keys: list[str]) -> str | None:
    expected = sorted(keys)
    if keys == expected:
        return None
    for actual, wanted in zip(keys, expected):
        if actual != wanted:
            return f"found {actual!r}, expected {wanted!r}"
    return "keys are not sorted"


def _json_translation_issues(path: str) -> list[str]:
    try:
        with open(path, encoding="utf-8") as file:
            data = json.load(file)
    except (OSError, ValueError) as error:
        return [f"{path}: could not read JSON: {error}"]

    if not isinstance(data, dict):
        return [f"{path}: expected a JSON object"]

    keys = list(data)
    if "language" in keys and keys[0] != "language":
        return [f'{path}: "language" must be the first key']
    entries = [key for key in keys if key not in TRANSLATION_METADATA_KEYS]
    problem = _first_sort_problem(entries)
    if problem:
        return [f"{path}: translation keys are not sorted ({problem})"]
    return []


def _xml_translation_issues(path: str) -> list[str]:
    try:
        root = ET.parse(path).getroot()
    except (OSError, ET.ParseError) as error:
        return [f"{path}: could not read XML: {error}"]

    names = [element.get("name") for element in root if element.get("name")]
    problem = _first_sort_problem([name for name in names if name])
    if problem:
        return [f"{path}: translation keys are not sorted ({problem})"]
    return []


def _translation_sort_issues() -> list[str]:
    issues = []
    for path in sorted(glob.glob(TRANSLATION_JSON_GLOB)):
        issues.extend(_json_translation_issues(path))
    for pattern in TRANSLATION_XML_GLOBS:
        for path in sorted(glob.glob(pattern)):
            issues.extend(_xml_translation_issues(path))
    return issues


def _cooldown_days(variable: str, default: int) -> float:
    raw = os.environ.get(variable, str(default))
    try:
        days = float(raw)
    except ValueError:
        raise SystemExit(f"error: {variable} must be a number, got {raw!r}")
    if days < 0:
        raise SystemExit(
            f"error: {variable} must not be negative, got {raw!r}"
        )
    return days


def _coordinates(name: str) -> tuple[str, str]:
    if ":" in name:
        group, artifact = name.split(":", 1)
        return group, artifact
    # Gradle plugin ids are published as marker artifacts, e.g.
    # org.jetbrains.kotlin.jvm -> org.jetbrains.kotlin.jvm:
    # org.jetbrains.kotlin.jvm.gradle.plugin.
    return name, f"{name}.gradle.plugin"


def _artifact_files(group: str, artifact: str, version: str) -> tuple[str, ...]:
    group_path = group.replace(".", "/")
    stem = f"{group_path}/{artifact}/{version}/{artifact}-{version}"
    # Prefer the POM (published with the release), then its checksum because
    # Google Maven omits Last-Modified from some POM responses, and finally the
    # Gradle module metadata.
    return (f"{stem}.pom", f"{stem}.pom.sha1", f"{stem}.module")


def _last_modified(url: str):
    request = urllib.request.Request(url, method="HEAD")
    try:
        with urllib.request.urlopen(request, timeout=10) as response:
            value = response.headers.get("Last-Modified")
    except urllib.error.HTTPError as error:
        if error.code not in (403, 405):
            return None
        # A few repositories reject HEAD requests; fetch headers with GET.
        try:
            with urllib.request.urlopen(
                urllib.request.Request(url, method="GET"), timeout=10
            ) as response:
                value = response.headers.get("Last-Modified")
        except OSError:
            return None
    except OSError:
        return None

    if not value:
        return None
    try:
        return email.utils.parsedate_to_datetime(value)
    except (TypeError, ValueError):
        return None


@functools.lru_cache(maxsize=None)
def _gradle_versions():
    request = urllib.request.Request("https://services.gradle.org/versions/all")
    try:
        with urllib.request.urlopen(request, timeout=10) as response:
            return json.load(response)
    except (OSError, ValueError):
        return None


def _gradle_release_timestamp(version: str):
    versions = _gradle_versions()
    if versions is None:
        return None
    for release in versions:
        if release.get("version") != version:
            continue
        build_time = release.get("buildTime")
        if not build_time:
            return None
        try:
            return datetime.datetime.strptime(build_time, "%Y%m%d%H%M%S%z")
        except ValueError:
            return None
    return None


@functools.lru_cache(maxsize=None)
def _release_timestamp(name: str, version: str):
    if name == "Gradle":
        return _gradle_release_timestamp(version)
    group, artifact = _coordinates(name)
    for repository in MAVEN_REPOSITORIES:
        for path in _artifact_files(group, artifact, version):
            timestamp = _last_modified(f"{repository}/{path}")
            if timestamp is not None:
                return timestamp
    return None


def _is_within_cooldown(issue, cooldown_days: float, now) -> bool:
    if cooldown_days <= 0 or issue.get("id") not in COOLDOWN_ISSUE_IDS:
        return False

    match = VERSION_MESSAGE.match((issue.get("message") or "").strip())
    if not match:
        return False

    name = match.group("name")
    version = match.group("new")
    released = _release_timestamp(name, version)
    if released is None:
        print(
            f"warning: could not determine when {name} {version} was released; "
            "treating the finding as outdated",
            file=sys.stderr,
        )
        return False
    if released.tzinfo is None:
        released = released.replace(tzinfo=datetime.timezone.utc)

    age = now - released
    if age >= datetime.timedelta(days=cooldown_days):
        return False

    print(
        f"Ignoring {issue.get('id')} for {name} {version}: released "
        f"{age.total_seconds() / 86400:.1f} days ago "
        f"(cooldown {cooldown_days:g} days)"
    )
    return True


def main() -> int:
    if "--translations-only" in sys.argv[1:]:
        issues = _translation_sort_issues()
        if issues:
            print(f"{len(issues)} translation key order issue(s) found:", file=sys.stderr)
            for issue in issues:
                print(f"  {issue}", file=sys.stderr)
            return 1
        print("Translation keys are sorted.")
        return 0

    cooldown_days = _cooldown_days(
        "VERSION_COOLDOWN_DAYS", DEFAULT_VERSION_COOLDOWN_DAYS
    )
    now = datetime.datetime.now(datetime.timezone.utc)

    reports = sorted(glob.glob("app/build/reports/lint-results-*.xml"))
    if not reports:
        print(
            "error: no lint XML reports found under app/build/reports; "
            "run ./gradlew :app:lintDebug :app:lintRelease first",
            file=sys.stderr,
        )
        return 1

    issues = []
    for report in reports:
        root = ET.parse(report).getroot()
        for issue in root.findall("issue"):
            if _is_within_cooldown(issue, cooldown_days, now):
                continue
            location = issue.find("location")
            where = ""
            if location is not None:
                path = location.get("file")
                line = location.get("line")
                if path:
                    where = f" ({path}{':' + line if line else ''})"
            issues.append(
                f"{issue.get('severity')}: {issue.get('id')}: "
                f"{issue.get('message')}{where}"
            )

    issues.extend(_translation_sort_issues())

    if issues:
        print(f"{len(issues)} lint issue(s) found:", file=sys.stderr)
        for issue in issues:
            print(f"  {issue}", file=sys.stderr)
        return 1

    print(f"No lint issues found in {len(reports)} report(s): {', '.join(reports)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
