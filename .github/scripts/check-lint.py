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

The script also validates the Android string resources and the web control panel
JSON strings: every language must have the matching Android and web files, every
translation must contain all keys from the English file (except Android strings
marked ``translatable="false"``), and keys must stay in alphabetical order so
translation files remain easy to diff and merge. Pass ``--translations-only`` to
run only those checks.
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
TRANSLATION_ENGLISH_JSON = "app/src/main/assets/ui/strings.en.json"
TRANSLATION_XML_BASE = "app/src/main/res/values/strings.xml"
TRANSLATION_XML_GLOB = "app/src/main/res/values-*/strings.xml"
TRANSLATION_LOCALES_CONFIG = "app/src/main/res/xml/locales_config.xml"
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


def _canonical_language_tag(tag: str) -> str:
    tag = tag.strip()
    if not tag:
        return ""
    # Android BCP 47 resource qualifiers use ``b+lang+Script`` while legacy
    # qualifiers encode regions as ``-rXX``.
    if tag.startswith("b+"):
        tag = tag[2:].replace("+", "-")
    else:
        parts = []
        for index, part in enumerate(tag.split("-")):
            if (
                index > 0
                and len(part) == 3
                and part[0] == "r"
                and part[1:].isalpha()
            ):
                parts.append(part[1:])
            else:
                parts.append(part)
        tag = "-".join(parts)

    normalized = []
    for index, part in enumerate(tag.split("-")):
        if index == 0:
            normalized.append(part.lower())
        elif len(part) == 4 and part.isalpha():
            normalized.append(part.title())
        elif (len(part) == 2 and part.isalpha()) or (
            len(part) == 3 and part.isdigit()
        ):
            normalized.append(part.upper())
        else:
            normalized.append(part)
    tag = "-".join(normalized)

    # Android's bare ``zh`` resources and web file serve Simplified Chinese,
    # matching the ``zh-Hans`` entry in the language selector and locale config.
    if tag == "zh":
        tag = "zh-Hans"
    return tag


def _json_file_language(path: str) -> str:
    name = os.path.basename(path)
    prefix = "strings."
    suffix = ".json"
    if not (name.startswith(prefix) and name.endswith(suffix)):
        return ""
    return _canonical_language_tag(name[len(prefix) : -len(suffix)])


def _xml_file_language(path: str) -> str:
    directory = os.path.basename(os.path.dirname(path))
    if directory == "values":
        return "en"
    if directory.startswith("values-"):
        return _canonical_language_tag(directory[len("values-") :])
    return ""


def _json_translation_issues(
    path: str, english_keys: set[str] | None = None
) -> tuple[dict | None, list[str]]:
    try:
        with open(path, encoding="utf-8") as file:
            data = json.load(file)
    except (OSError, ValueError) as error:
        return None, [f"{path}: could not read JSON: {error}"]

    if not isinstance(data, dict):
        return None, [f"{path}: expected a JSON object"]

    issues = []
    keys = list(data)
    if "language" in keys and keys[0] != "language":
        issues.append(f'{path}: "language" must be the first key')
    entries = [key for key in keys if key not in TRANSLATION_METADATA_KEYS]
    problem = _first_sort_problem(entries)
    if problem:
        issues.append(f"{path}: translation keys are not sorted ({problem})")

    if english_keys is not None:
        actual = set(data)
        missing = sorted(english_keys - actual)
        extra = sorted(actual - english_keys)
        if missing:
            issues.append(
                f"{path}: missing translation key(s) from English: "
                f"{', '.join(missing)}"
            )
        if extra:
            issues.append(
                f"{path}: translation key(s) not present in English: "
                f"{', '.join(extra)}"
            )
    return data, issues


def _xml_entries(path: str) -> tuple[list[tuple[str, str | None]] | None, list[str]]:
    try:
        root = ET.parse(path).getroot()
    except (OSError, ET.ParseError) as error:
        return None, [f"{path}: could not read XML: {error}"]

    entries = []
    for element in root:
        name = element.get("name")
        if name:
            entries.append((name, element.get("translatable")))
    return entries, []


def _xml_translation_issues(
    path: str,
    entries: list[tuple[str, str | None]],
    english_all_keys: set[str] | None = None,
    english_required_keys: set[str] | None = None,
) -> list[str]:
    issues = []
    names = [name for name, _ in entries]
    problem = _first_sort_problem(names)
    if problem:
        issues.append(f"{path}: translation keys are not sorted ({problem})")

    if english_all_keys is not None and english_required_keys is not None:
        actual = set(names)
        missing = sorted(english_required_keys - actual)
        extra = sorted(actual - english_all_keys)
        if missing:
            issues.append(
                f"{path}: missing translation key(s) from English: "
                f"{', '.join(missing)}"
            )
        if extra:
            issues.append(
                f"{path}: translation key(s) not present in English: "
                f"{', '.join(extra)}"
            )
    return issues


def _declared_languages() -> set[str]:
    tags = set()
    try:
        root = ET.parse(TRANSLATION_LOCALES_CONFIG).getroot()
        for element in root:
            for key, value in element.attrib.items():
                if key == "name" or key.endswith("}name"):
                    tags.add(value)
    except (OSError, ET.ParseError):
        pass

    try:
        root = ET.parse(TRANSLATION_XML_BASE).getroot()
        for array in root.findall("string-array"):
            if array.get("name") != "app_language_values":
                continue
            for item in array.findall("item"):
                if item.text and item.text.strip():
                    tags.add(item.text.strip())
    except (OSError, ET.ParseError):
        pass

    return {_canonical_language_tag(tag) for tag in tags if tag.strip()}


def _translation_issues() -> list[str]:
    issues = []

    english_json, english_json_issues = _json_translation_issues(
        TRANSLATION_ENGLISH_JSON
    )
    issues.extend(english_json_issues)
    english_json_keys = set(english_json) if english_json is not None else None

    json_languages: dict[str, list[str]] = {}
    for path in sorted(glob.glob(TRANSLATION_JSON_GLOB)):
        is_english = os.path.abspath(path) == os.path.abspath(
            TRANSLATION_ENGLISH_JSON
        )
        if not is_english:
            _, file_issues = _json_translation_issues(path, english_json_keys)
            issues.extend(file_issues)
        language = _json_file_language(path)
        if language:
            json_languages.setdefault(language, []).append(path)

    base_entries, base_issues = _xml_entries(TRANSLATION_XML_BASE)
    issues.extend(base_issues)
    english_all_keys = None
    english_required_keys = None
    if base_entries is not None:
        issues.extend(_xml_translation_issues(TRANSLATION_XML_BASE, base_entries))
        english_all_keys = {name for name, _ in base_entries}
        english_required_keys = {
            name
            for name, translatable in base_entries
            if (translatable or "").lower() != "false"
        }

    xml_languages: dict[str, list[str]] = {}
    if os.path.exists(TRANSLATION_XML_BASE) or base_entries is not None:
        xml_languages.setdefault("en", []).append(TRANSLATION_XML_BASE)
    for path in sorted(glob.glob(TRANSLATION_XML_GLOB)):
        entries, file_issues = _xml_entries(path)
        issues.extend(file_issues)
        if entries is not None:
            issues.extend(
                _xml_translation_issues(
                    path,
                    entries,
                    english_all_keys,
                    english_required_keys,
                )
            )
        language = _xml_file_language(path)
        if language:
            xml_languages.setdefault(language, []).append(path)

    languages = (
        _declared_languages() | set(json_languages) | set(xml_languages)
    )
    languages.discard("")
    for language in sorted(languages):
        if language not in json_languages:
            issues.append(
                f"missing web translation file for language {language!r}: "
                "expected app/src/main/assets/ui/strings.<language>.json"
            )
        if language not in xml_languages:
            issues.append(
                f"missing Android translation file for language {language!r}: "
                "expected app/src/main/res/values-<qualifier>/strings.xml"
            )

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
        issues = _translation_issues()
        if issues:
            print(f"{len(issues)} translation issue(s) found:", file=sys.stderr)
            for issue in issues:
                print(f"  {issue}", file=sys.stderr)
            return 1
        print("Translations are valid: all files exist, all keys are present, and keys are sorted.")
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

    issues.extend(_translation_issues())

    if issues:
        print(f"{len(issues)} lint issue(s) found:", file=sys.stderr)
        for issue in issues:
            print(f"  {issue}", file=sys.stderr)
        return 1

    print(f"No lint issues found in {len(reports)} report(s): {', '.join(reports)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
