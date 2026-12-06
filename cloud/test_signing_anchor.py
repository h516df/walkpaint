"""Anchor regressions; only synthetic metadata, no production identity or credentials."""
import json, pathlib, tempfile, unittest
import signing_anchor as anchor

IDENTITY = {'certificateSha256': 'a' * 64, 'alias': 'fixture', 'schemaVersion': 1, 'repository': 'owner/name',
            'packageName': 'dev.synthetic.app', 'publishedTag': 'v9.99', 'publishedApkSha256': 'b' * 64}
CERT_TEXT = ("Verifies\nVerified using v1 scheme (JAR signing): true\n"
             "Signer #1 certificate DN: CN=Synthetic\n"
             "Signer #1 certificate SHA-256 digest: " + 'A' * 64 + "\n"
             "Signer #1 certificate SHA-1 digest: " + 'c' * 40 + "\n")


def write(value):
    path = pathlib.Path(tempfile.mkdtemp(prefix='anchor-fixture-')) / 'identity.json'
    path.write_text(json.dumps(value), encoding='utf8')
    return path


class IdentityShape(unittest.TestCase):
    def test_valid_identity_loads(self):
        self.assertEqual(anchor.load_identity(write(IDENTITY))['publishedTag'], 'v9.99')

    def test_missing_field_fails(self):
        broken = dict(IDENTITY)
        broken.pop('publishedApkSha256')
        with self.assertRaisesRegex(anchor.AnchorError, 'SIGNING_IDENTITY_MISSING_PUBLISHEDAPKSHA256'):
            anchor.load_identity(write(broken))

    def test_uppercase_or_short_digest_fails(self):
        for value in ('A' * 64, 'a' * 63):
            with self.assertRaisesRegex(anchor.AnchorError, 'SIGNING_IDENTITY_CERTIFICATE_MALFORMED'):
                anchor.load_identity(write(dict(IDENTITY, certificateSha256=value)))

    def test_unsupported_schema_fails(self):
        with self.assertRaisesRegex(anchor.AnchorError, 'SIGNING_IDENTITY_SCHEMA_UNSUPPORTED'):
            anchor.load_identity(write(dict(IDENTITY, schemaVersion=2)))

    def test_malformed_package_and_tag_fail(self):
        with self.assertRaisesRegex(anchor.AnchorError, 'SIGNING_IDENTITY_PACKAGE_MALFORMED'):
            anchor.load_identity(write(dict(IDENTITY, packageName='Cn.Walkpaint')))
        with self.assertRaisesRegex(anchor.AnchorError, 'SIGNING_IDENTITY_PUBLISHED_TAG_MALFORMED'):
            anchor.load_identity(write(dict(IDENTITY, publishedTag='0.70')))

    def test_unreadable_file_fails_closed(self):
        path = pathlib.Path(tempfile.mkdtemp(prefix='anchor-fixture-')) / 'identity.json'
        path.write_text('{not json', encoding='utf8')
        with self.assertRaisesRegex(anchor.AnchorError, 'SIGNING_IDENTITY_UNREADABLE'):
            anchor.load_identity(path)


class PublishedCertificate(unittest.TestCase):
    def test_replaced_key_is_rejected(self):
        # This is the failure the anchor exists for: file edits alone must not pass.
        with self.assertRaisesRegex(anchor.AnchorError, 'SIGNING_ANCHOR_MISMATCH'):
            anchor.check_certificate(IDENTITY, {'d' * 64})

    def test_matching_key_passes(self):
        self.assertEqual(anchor.check_certificate(IDENTITY, {'a' * 64}), 'a' * 64)

    def test_additional_signer_is_rejected(self):
        with self.assertRaisesRegex(anchor.AnchorError, 'SIGNING_ANCHOR_MISMATCH'):
            anchor.check_certificate(IDENTITY, {'a' * 64, 'd' * 64})

    def test_digest_is_parsed_from_apksigner_output(self):
        self.assertEqual(anchor.parse_certificates(CERT_TEXT), {'a' * 64})

    def test_output_without_digest_is_rejected(self):
        with self.assertRaisesRegex(anchor.AnchorError, 'SIGNED_APK_CERTIFICATE_UNREADABLE'):
            anchor.parse_certificates('Verifies\n')


class PublicationRecord(unittest.TestCase):
    def test_matching_record_passes(self):
        self.assertEqual(anchor.check_publication_record(IDENTITY, 'v9.99', 'b' * 64), 'v9.99')

    def test_stale_tag_is_rejected(self):
        with self.assertRaisesRegex(anchor.AnchorError, 'SIGNING_RECORD_TAG_DRIFT'):
            anchor.check_publication_record(IDENTITY, 'v9.98', 'b' * 64)

    def test_stale_apk_digest_is_rejected(self):
        with self.assertRaisesRegex(anchor.AnchorError, 'SIGNING_RECORD_APK_DRIFT'):
            anchor.check_publication_record(IDENTITY, 'v9.99', 'e' * 64)


class AssetChoice(unittest.TestCase):
    def test_arm64_apk_is_preferred(self):
        assets = [{'name': 'notes.txt'}, {'name': 'WalkPaint-v1-arm64.apk'}, {'name': 'WalkPaint-v1-x86.apk'}]
        self.assertEqual(anchor.select_asset(assets)['name'], 'WalkPaint-v1-arm64.apk')

    def test_single_apk_is_accepted(self):
        self.assertEqual(anchor.select_asset([{'name': 'app.apk'}])['name'], 'app.apk')

    def test_release_without_apk_is_rejected(self):
        with self.assertRaisesRegex(anchor.AnchorError, 'PUBLISHED_RELEASE_HAS_NO_APK'):
            anchor.select_asset([{'name': 'notes.txt'}])

    def test_ambiguous_release_is_rejected(self):
        assets = [{'name': 'app-one.apk'}, {'name': 'app-two.apk'}]
        with self.assertRaisesRegex(anchor.AnchorError, 'PUBLISHED_RELEASE_AMBIGUOUS_APK'):
            anchor.select_asset(assets)


if __name__ == '__main__':
    unittest.main()
