#!/usr/bin/env python3
"""Report outdated Gradle dependencies and known vulnerabilities (OSV).

Reads every `"group:artifact:version"` string and the plugin versions in the
root build script, looks up the newest stable release in Google Maven, Maven
Central or the Gradle Plugin Portal, and queries OSV (api.osv.dev) for known
vulnerabilities of the version in use. Exit code 1 if OSV reports anything.
"""
import json
import pathlib
import re
import sys
import urllib.request
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parents[2]
UNSTABLE = re.compile(r"(alpha|beta|rc|dev|eap|snapshot|-m\d|preview|pre)", re.I)

GOOGLE = "https://dl.google.com/android/maven2"
CENTRAL = "https://repo1.maven.org/maven2"
PORTAL = "https://plugins.gradle.org/m2"

PLUGINS = {
    'kotlin("multiplatform")': ("org.jetbrains.kotlin", "kotlin-gradle-plugin"),
    'id("com.android.application")': ("com.android.tools.build", "gradle"),
    'id("app.cash.sqldelight")': ("app.cash.sqldelight", "gradle-plugin"),
}
FOOJAY = ("org.gradle.toolchains.foojay-resolver-convention",
          "org.gradle.toolchains.foojay-resolver-convention.gradle.plugin")


def fetch(url, data=None):
    req = urllib.request.Request(url, data=data, headers={
        "User-Agent": "email-rethink-dependency-report",
        "Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=30) as response:
        return response.read()


def latest(group, artifact):
    path = f"{group.replace('.', '/')}/{artifact}/maven-metadata.xml"
    for repo in (GOOGLE, CENTRAL, PORTAL):
        try:
            root = ET.fromstring(fetch(f"{repo}/{path}"))
        except Exception:
            continue
        versions = [v.text for v in root.iter("version") if v.text and not UNSTABLE.search(v.text)]
        if versions:
            return max(versions, key=version_key)
    return "?"


def version_key(version):
    return [int(p) if p.isdigit() else -1 for p in re.split(r"[.\-]", version)]


def main():
    used = {}
    for script in ROOT.rglob("*.gradle.kts"):
        if "build" in script.parts[len(ROOT.parts):-1]:
            continue
        text = script.read_text()
        for g, a, v in re.findall(r'"([\w.\-]+):([\w.\-]+):([\w.\-]+?)(?:@\w+)?"', text):
            used[(g, a)] = v
        for marker, coords in PLUGINS.items():
            m = re.search(re.escape(marker) + r'\s+version\s+"([^"]+)"', text)
            if m:
                used[coords] = m.group(1)
        m = re.search(r'foojay-resolver-convention"\)\s+version\s+"([^"]+)"', text)
        if m:
            used[FOOJAY] = m.group(1)

    print("## Gradle-Abhängigkeiten")
    print(f"{'Paket':70} {'genutzt':>14} {'neueste':>14}")
    for (g, a), v in sorted(used.items()):
        newest = latest(g, a)
        mark = "" if newest in (v, "?") else "  <-- veraltet"
        print(f"{g + ':' + a:70} {v:>14} {newest:>14}{mark}")

    wrapper = (ROOT / "gradle/wrapper/gradle-wrapper.properties").read_text()
    current = json.loads(fetch("https://services.gradle.org/versions/current"))["version"]
    print(f"\nGradle-Wrapper: {re.search(r'gradle-([\d.]+)-bin', wrapper).group(1)}, neueste {current}")

    print("\n## OSV-Schwachstellen (Maven)")
    queries = [{"package": {"ecosystem": "Maven", "name": f"{g}:{a}"}, "version": v}
               for (g, a), v in sorted(used.items())]
    results = json.loads(fetch("https://api.osv.dev/v1/querybatch",
                               json.dumps({"queries": queries}).encode()))["results"]
    found = False
    for query, result in zip(queries, results):
        for vuln in result.get("vulns", []):
            found = True
            print(f"{query['package']['name']} {query['version']}: {vuln['id']}")
    if not found:
        print("keine bekannten Schwachstellen")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
