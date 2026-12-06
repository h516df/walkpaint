"""Device-acceptance gate regressions; synthetic records only, never real device claims."""
import datetime, json, pathlib, subprocess, sys, tempfile, unittest
import device_acceptance as gate

NOW = datetime.datetime(2026, 12, 6, 12, 0, tzinfo=datetime.timezone.utc)
APK = 'a' * 64
COMMIT = 'b' * 40
CHECKS = {name: {'result': 'pass', 'evidence': '户外实测记录'} for name in gate.CHECKLIST}


def record(**overrides):
    base = {
        'source_commit': COMMIT,
        'counts': {'tests': 552, 'failures': 0, 'errors': 0, 'skipped': 0},
        'status': 'passed',
        'device_acceptance': 'passed',
        'device': {'model': 'Pixel 8 Pro', 'android': '16', 'api': 36, 'abi': 'arm64-v8a'},
        'apk_sha256': APK,
        'accepted_at': '2026-12-05T22:00:00+08:00',
        'checks': dict(CHECKS),
    }
    base.update(overrides)
    return base


def codes_for(value, **context):
    """Reason codes for a literal record, without re-injecting defaults."""
    try:
        gate.require(value, now=NOW, **context)
    except gate.AcceptanceError as error:
        return error.codes
    return ()


def failing(**overrides):
    return codes_for(record(**overrides))


class RecordLoading(unittest.TestCase):
    def test_missing_record_fails_closed(self):
        with self.assertRaisesRegex(gate.AcceptanceError, 'ACCEPTANCE_RECORD_MISSING'):
            gate.load_record(pathlib.Path(tempfile.mkdtemp()) / 'checks.json')

    def test_unreadable_and_non_object_fail(self):
        folder = pathlib.Path(tempfile.mkdtemp())
        (folder / 'broken.json').write_text('{not json', encoding='utf8')
        (folder / 'list.json').write_text('[1,2]', encoding='utf8')
        with self.assertRaisesRegex(gate.AcceptanceError, 'ACCEPTANCE_RECORD_UNREADABLE'):
            gate.load_record(folder / 'broken.json')
        with self.assertRaisesRegex(gate.AcceptanceError, 'ACCEPTANCE_RECORD_NOT_OBJECT'):
            gate.load_record(folder / 'list.json')

    def test_record_path_is_versioned(self):
        self.assertEqual(gate.record_path('root', '9.99'), pathlib.Path('root/docs/acceptance/v9.99/checks.json'))


class PassedClaim(unittest.TestCase):
    def test_complete_evidence_backs_a_release(self):
        self.assertEqual('passed', gate.require(record(), now=NOW)['status'])

    def test_a_claim_without_a_device_is_refused(self):
        codes = failing(device=None)
        self.assertIn('DEVICE_ACCEPTANCE_DEVICE_MISSING', codes)

    def test_device_identity_must_be_complete_and_arm64(self):
        codes = failing(device={'model': 'Pixel', 'android': '', 'api': 36, 'abi': 'x86_64'})
        self.assertIn('DEVICE_ACCEPTANCE_DEVICE_ANDROID_MISSING', codes)
        self.assertIn('DEVICE_ACCEPTANCE_ABI_NOT_ARM64', codes)

    def test_claim_must_be_about_the_bytes_being_published(self):
        self.assertEqual(('DEVICE_ACCEPTANCE_APK_MISMATCH',), failing_with(apk_sha256='c' * 64))

    def test_uppercase_or_short_digest_is_not_a_digest(self):
        for value in ('A' * 64, 'a' * 63, ''):
            self.assertIn('DEVICE_ACCEPTANCE_APK_MISSING', failing(apk_sha256=value))

    def test_claim_must_name_the_released_commit(self):
        self.assertEqual(('DEVICE_ACCEPTANCE_SOURCE_MISMATCH',), failing_with(source_commit='c' * 40))

    def test_stale_claim_is_not_evidence_for_today(self):
        codes = failing(accepted_at='2026-09-01T00:00:00Z')
        self.assertIn('DEVICE_ACCEPTANCE_STALE', codes)

    def test_future_dated_claim_is_refused(self):
        self.assertIn('DEVICE_ACCEPTANCE_DATE_IN_FUTURE', failing(accepted_at='2026-12-30T00:00:00Z'))

    def test_date_without_a_zone_cannot_be_compared(self):
        self.assertIn('DEVICE_ACCEPTANCE_DATE_WITHOUT_ZONE', failing(accepted_at='2026-12-05T22:00:00'))

    def test_date_missing_or_garbage(self):
        self.assertIn('DEVICE_ACCEPTANCE_DATE_MISSING', failing(accepted_at=''))
        self.assertIn('DEVICE_ACCEPTANCE_DATE_MALFORMED', failing(accepted_at='last tuesday'))


class Checklist(unittest.TestCase):
    def test_every_outdoor_property_must_be_recorded(self):
        checks = dict(CHECKS)
        checks.pop('screen_off_recording')
        self.assertIn('DEVICE_ACCEPTANCE_CHECK_SCREEN_OFF_RECORDING_UNRECORDED', failing(checks=checks))

    def test_a_failed_item_blocks_the_release(self):
        checks = dict(CHECKS, battery_2h={'result': 'fail', 'evidence': '两小时掉电 40%'})
        self.assertIn('DEVICE_ACCEPTANCE_CHECK_BATTERY_2H_NOT_PASSED', failing(checks=checks))

    def test_pass_without_evidence_is_not_a_pass(self):
        checks = dict(CHECKS, outdoor_record={'result': 'pass', 'evidence': '   '})
        self.assertIn('DEVICE_ACCEPTANCE_CHECK_OUTDOOR_RECORD_EVIDENCE_MISSING', failing(checks=checks))

    def test_the_upgrade_red_line_is_mandatory(self):
        self.assertIn('upgrade_in_place_preserves_history', gate.CHECKLIST)


class AbsentPass(unittest.TestCase):
    def test_not_run_blocks_unless_acknowledged(self):
        value = record(device_acceptance='not run', device_acceptance_reason='无可用真机')
        self.assertEqual(('DEVICE_ACCEPTANCE_NOT_RUN',), failing(**value))
        self.assertEqual('acknowledged', gate.require(value, acknowledged=True, now=NOW)['status'])

    def test_acknowledgement_records_the_reason(self):
        value = record(device_acceptance='blocked', device_acceptance_reason='外出未完成')
        decision = gate.require(value, acknowledged=True, now=NOW)
        self.assertEqual(('acknowledged', 'blocked', '外出未完成'),
                         (decision['status'], decision['device_acceptance'], decision['reason']))

    def test_state_spelling_variants_are_one_state(self):
        for spelling in ('Not Run', 'not_run', ' NOT  RUN '):
            self.assertIn('DEVICE_ACCEPTANCE_NOT_RUN', codes_for(record(device_acceptance=spelling)))

    def test_unknown_state_never_passes_even_when_acknowledged(self):
        value = record(device_acceptance='partially verified')
        self.assertEqual(('DEVICE_ACCEPTANCE_STATE_UNKNOWN',), failing(**value))
        with self.assertRaisesRegex(gate.AcceptanceError, 'DEVICE_ACCEPTANCE_STATE_UNKNOWN'):
            gate.require(value, acknowledged=True, now=NOW)

    def test_missing_state_field_is_unknown_not_assumed_passed(self):
        value = record()
        value.pop('device_acceptance')
        self.assertEqual(('DEVICE_ACCEPTANCE_STATE_UNKNOWN',), codes_for(value))


class RunRecord(unittest.TestCase):
    def test_failed_host_run_is_never_forgiven(self):
        value = record(device_acceptance='not run', counts={'tests': 5, 'failures': 3, 'errors': 0, 'skipped': 0})
        codes = failing(**value)
        self.assertIn('ACCEPTANCE_FAILURES_NONZERO', codes)
        with self.assertRaisesRegex(gate.AcceptanceError, 'ACCEPTANCE_FAILURES_NONZERO'):
            gate.require(value, acknowledged=True, now=NOW)

    def test_errored_run_is_never_forgiven(self):
        value = record(device_acceptance='not run',
                       counts={'tests': 5, 'failures': 0, 'errors': 1, 'skipped': 0})
        with self.assertRaisesRegex(gate.AcceptanceError, 'ACCEPTANCE_ERRORS_NONZERO'):
            gate.require(value, acknowledged=True, now=NOW)

    def test_non_passed_status_is_refused(self):
        self.assertIn('ACCEPTANCE_RUN_NOT_PASSED', failing(status='failed'))

    def test_missing_counts_is_refused(self):
        value = record()
        value.pop('counts')
        self.assertIn('ACCEPTANCE_COUNTS_MISSING', codes_for(value))


class Template(unittest.TestCase):
    def test_template_cannot_pass_by_accident(self):
        import check_device_acceptance as cli
        skeleton = cli.template('9.99')
        self.assertTrue(gate.violations(skeleton, now=NOW))
        with self.assertRaises(gate.AcceptanceError):
            gate.require(skeleton, acknowledged=True, now=NOW)


class CommandLine(unittest.TestCase):
    """The gate is only worth having if the release path can invoke it and read the exit code."""

    def run_gate(self, record_value, *extra):
        root = pathlib.Path(tempfile.mkdtemp(prefix='acceptance-root-'))
        (root / 'app').mkdir()
        (root / 'app' / 'build.gradle.kts').write_text('versionName = "9.99"', encoding='utf8')
        folder = root / 'docs' / 'acceptance' / 'v9.99'
        folder.mkdir(parents=True)
        (folder / 'checks.json').write_text(json.dumps(record_value, ensure_ascii=False), encoding='utf8')
        proc = subprocess.run([sys.executable, str(pathlib.Path(__file__).with_name('check_device_acceptance.py')),
                               '--root', str(root), '--now', '2026-12-06T12:00:00+00:00', *extra],
                              capture_output=True, text=True, encoding='utf8')
        return proc.returncode, json.loads(proc.stdout)

    def test_not_run_exits_one_with_a_reason_code(self):
        code, receipt = self.run_gate(record(device_acceptance='not run', device_acceptance_reason='无真机'))
        self.assertEqual(1, code)
        self.assertEqual('DEVICE_ACCEPTANCE_NOT_RUN', receipt['reason'])

    def test_acknowledged_gap_exits_zero_but_stays_visible(self):
        code, receipt = self.run_gate(
            record(device_acceptance='not run', device_acceptance_reason='无真机'),
            '--acknowledge-unverified-device')
        self.assertEqual(0, code)
        self.assertEqual(('acknowledged', '无真机'), (receipt['status'], receipt['acknowledgedReason']))

    def test_missing_record_exits_one(self):
        root = pathlib.Path(tempfile.mkdtemp(prefix='acceptance-root-'))
        (root / 'app').mkdir()
        (root / 'app' / 'build.gradle.kts').write_text('versionName = "9.99"', encoding='utf8')
        proc = subprocess.run([sys.executable, str(pathlib.Path(__file__).with_name('check_device_acceptance.py')),
                               '--root', str(root), '--now', '2026-12-06T12:00:00+00:00'],
                              capture_output=True, text=True, encoding='utf8')
        self.assertEqual(1, proc.returncode)
        self.assertEqual('ACCEPTANCE_RECORD_MISSING', json.loads(proc.stdout)['reason'])


def failing_with(**context):
    try:
        gate.require(record(), now=NOW, **context)
    except gate.AcceptanceError as error:
        return error.codes
    return ()


if __name__ == '__main__':
    unittest.main()
