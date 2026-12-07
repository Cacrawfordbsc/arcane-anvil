#!/usr/bin/env python3
"""Fail-closed checks for the packaged public Android identity and signing cert."""
import argparse
import hashlib
import re
from pathlib import Path
import xml.etree.ElementTree as ET

PACKAGE = 'com.arcaneanvil.app'
NS = '{http://schemas.android.com/apk/res/android}'


def need(condition, message):
    if not condition:
        raise ValueError(message)


def check_source(text):
    root = ET.fromstring(text)
    app = root.find('application')
    need(app is not None and app.get(NS+'debuggable', 'false') == 'false', 'Source is debuggable or missing application')
    need(not app.findall('profileable'), 'Unexpected source profiling configuration')
    acts = [a for a in app.findall('activity') if a.get(NS+'name', '').endswith('AnvilTestActivity')]
    need(len(acts) == 1 and acts[0].get(NS+'enabled') == 'false' and acts[0].get(NS+'permission') == 'android.permission.DUMP', 'Benchmark activity not disabled and protected in source')


def blocks(text):
    result = []
    current = None
    for line in text.splitlines():
        element = re.match(r'^(\s*)E: (\S+)', line)
        if element:
            current = (len(element[1]), element[2], {})
            result.append(current)
        elif current:
            attr = re.match(r'^\s*A: (?:android:)?([^\s(=]+)(?:\([^)]*\))?=(.*)$', line)
            if attr:
                value = attr[2]
                string = re.match(r'^"([^"]*)"', value)
                boolean = re.match(r'^\(type 0x12\)0x([0-9a-f]+)', value, re.I)
                current[2][attr[1]] = string[1] if string else bool(int(boolean[1], 16)) if boolean else value
    return result


def check_manifest(badging, manifest):
    match = re.search(r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']*)'", badging, re.M)
    need(match and match[1] == PACKAGE and int(match[2]) > 0, 'Unexpected public package ID/version code')
    need(not re.search(r'^application-debuggable\s*$', badging, re.M), 'APK is debuggable')
    elements = blocks(manifest)
    roots = [a for _, name, a in elements if name == 'manifest']
    need(len(roots) == 1 and roots[0].get('package') == PACKAGE, 'Packaged manifest ID mismatch')
    apps = [a for _, name, a in elements if name == 'application']
    need(len(apps) == 1 and apps[0].get('debuggable', False) is False, 'Unexpected packaged debuggable attribute')
    need(not any(name == 'profileable' for _, name, _ in elements), 'Unexpected profiling configuration')
    acts = [a for _, name, a in elements if name == 'activity' and str(a.get('name', '')).endswith('AnvilTestActivity')]
    need(len(acts) == 1 and acts[0].get('enabled') is False and acts[0].get('permission') == 'android.permission.DUMP', 'Benchmark activity is not disabled and protected')
    providers = {a.get('name'): a.get('authorities') for _, name, a in elements if name == 'provider'}
    expected = {'io.sentry.android.core.SentryInitProvider': 'SentryInitProvider', 'io.sentry.android.core.SentryPerformanceProvider': 'SentryPerformanceProvider', 'de.cketti.fileprovider.PublicFileProvider': 'publicfileprovider', 'forge.app.TelemetryExportProvider': 'telemetryexport'}
    for name, suffix in expected.items():
        need(providers.get(name) == PACKAGE + '.' + suffix, 'Unexpected provider authority: ' + name)
    return match[2], match[3]


def check_signature(signature, certificate):
    expected = hashlib.sha256(certificate).hexdigest()
    actual = re.findall(r'^Signer #\d+ certificate SHA-256 digest:\s*([a-f0-9]{64})\s*$', signature, re.M | re.I)
    need(len(actual) == 1 and actual[0].lower() == expected, 'APK signer does not match pinned public release certificate')
    need(re.search(r'^Verified using v2 scheme .*: true\s*$', signature, re.M), 'APK lacks verified v2 signature')
    return expected


def public_version_code(pom):
    ns = {'m': 'http://maven.apache.org/POM/4.0.0'}
    version = ET.parse(pom).getroot().findtext('m:properties/m:forge.fork.version', namespaces=ns)
    need(version is not None and re.fullmatch(r'(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)', version), 'Invalid fork version')
    major, minor, patch = map(int, version.split('.'))
    need(major <= 1099 and minor <= 999 and patch <= 999, 'Fork version outside Android version-code range')
    return 1000000000 + major * 1000000 + minor * 1000 + patch


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--source', type=Path)
    p.add_argument('--version-code', type=Path)
    p.add_argument('--expected-code', type=int)
    p.add_argument('--manifest', type=Path)
    p.add_argument('--badging', type=Path)
    p.add_argument('--signature', type=Path)
    p.add_argument('--certificate', type=Path)
    a = p.parse_args()
    try:
        if a.version_code:
            need(not any([a.source, a.manifest, a.badging, a.signature, a.certificate, a.expected_code]), 'Use version-code query separately')
            print(public_version_code(a.version_code))
        elif a.source:
            need(not any([a.manifest, a.badging, a.signature, a.certificate]), 'Use source check separately')
            check_source(a.source.read_text())
            print('Source manifest: benchmark disabled, non-debuggable')
        else:
            need(a.manifest and a.badging, 'Manifest and badging required')
            code, version = check_manifest(a.badging.read_text(), a.manifest.read_text())
            need(a.expected_code is None or int(code) == a.expected_code, "Packaged versionCode differs from public fork version")
            print(f'Public APK: {PACKAGE}, versionCode={code}, versionName={version}; non-debuggable; benchmark disabled')
            need(bool(a.signature) == bool(a.certificate), 'Signature and certificate required together')
            if a.signature:
                print('Verified private release certificate SHA-256:', check_signature(a.signature.read_text(), a.certificate.read_bytes()))
    except (OSError, ValueError, ET.ParseError) as exc:
        p.exit(1, f'ERROR: {exc}\n')


if __name__ == '__main__':
    main()
