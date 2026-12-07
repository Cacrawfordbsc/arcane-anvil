import hashlib
import importlib.util
from pathlib import Path
import unittest
import tempfile

spec = importlib.util.spec_from_file_location('public_apk', Path(__file__).resolve().parents[1] / 'scripts/verify-public-apk.py')
validator = importlib.util.module_from_spec(spec)
spec.loader.exec_module(validator)
BADGING = "package: name='com.arcaneanvil.app' versionCode='203' versionName='0.2.3'"
MANIFEST = '''E: manifest (line=1)
  A: package="com.arcaneanvil.app" (Raw: "com.arcaneanvil.app")
  E: application (line=2)
    A: android:debuggable(0x0101000f)=(type 0x12)0x0
    E: activity (line=3)
      A: android:name(0x01010003)="forge.app.AnvilTestActivity"
      A: android:enabled(0x0101000e)=(type 0x12)0x0
      A: android:permission(0x01010006)="android.permission.DUMP"
'''
for name, suffix in [('io.sentry.android.core.SentryInitProvider', 'SentryInitProvider'), ('io.sentry.android.core.SentryPerformanceProvider', 'SentryPerformanceProvider'), ('de.cketti.fileprovider.PublicFileProvider', 'publicfileprovider'), ('forge.app.TelemetryExportProvider', 'telemetryexport')]:
    MANIFEST += f'    E: provider (line=5)\n      A: android:name(0x01010003)="{name}"\n      A: android:authorities(0x01010018)="com.arcaneanvil.app.{suffix}"\n'


class PublicApkTests(unittest.TestCase):
    def test_public_version_codes(self):
        with tempfile.TemporaryDirectory() as tmp:
            pom = Path(tmp) / 'pom.xml'
            def code(version):
                pom.write_text('<project xmlns="http://maven.apache.org/POM/4.0.0"><properties><forge.fork.version>' + version + '</forge.fork.version></properties></project>')
                return validator.public_version_code(pom)
            self.assertEqual(code('0.2.3'), 1000002003)
            self.assertGreater(code('0.2.4'), code('0.2.3'))
            self.assertGreater(code('1.0.0'), code('0.999.999'))
            for invalid in ('0.2.1000', '0.1000.0', '1100.0.0', '0.02.3', '0.2.3-alpha'):
                with self.assertRaises(ValueError):
                    code(invalid)

    def test_valid(self):
        self.assertEqual(validator.check_manifest(BADGING, MANIFEST), ('203', '0.2.3'))

    def test_reject_wrong_package(self):
        with self.assertRaises(ValueError):
            validator.check_manifest(BADGING.replace('com.arcaneanvil.app', 'forge.app.dev'), MANIFEST)

    def test_reject_debuggable(self):
        with self.assertRaises(ValueError):
            validator.check_manifest(BADGING + '\napplication-debuggable', MANIFEST)

    def test_reject_benchmark(self):
        with self.assertRaises(ValueError):
            validator.check_manifest(BADGING, MANIFEST.replace('enabled(0x0101000e)=(type 0x12)0x0', 'enabled(0x0101000e)=(type 0x12)0xffffffff'))

    def test_reject_wrong_authority(self):
        with self.assertRaises(ValueError):
            validator.check_manifest(BADGING, MANIFEST.replace('com.arcaneanvil.app.telemetryexport', 'forge.app.dev.telemetryexport'))

    def test_signature(self):
        cert = b'fixture certificate bytes'
        digest = hashlib.sha256(cert).hexdigest()
        sig = f'Verified using v2 scheme (APK Signature Scheme v2): true\nSigner #1 certificate SHA-256 digest: {digest}\n'
        self.assertEqual(validator.check_signature(sig, cert), digest)
        with self.assertRaises(ValueError):
            validator.check_signature(sig, b'wrong certificate')
        with self.assertRaises(ValueError):
            validator.check_signature(sig + f'Signer #2 certificate SHA-256 digest: {digest}\n', cert)
        with self.assertRaises(ValueError):
            validator.check_signature(sig.replace('true', 'false'), cert)


if __name__ == '__main__':
    unittest.main()
