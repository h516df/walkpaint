#!/usr/bin/env python3
"""Fail-closed gate for the one claim CI cannot produce: a real phone in the real world.

`docs/acceptance/v<version>/checks.json` has carried a `device_acceptance` field since
v0.69, and nothing ever read it. A field nobody reads is worse than no field: every
release says "not run" in a place that looks like a record, and the omission stays
invisible for exactly as long as nobody asks. Meanwhile the outdoor properties this
app exists for — GPS fix under sky, fog that matches the path actually walked, a
recording that survives a locked screen and two hours of battery — have never been
verified by anything but prose.

This module turns that sentence into an executable contract:

  * `passed` is only accepted with a device identity, the APK digest that was actually
    installed, the source commit it was built from, a date inside the freshness window,
    and every checklist item carrying evidence. A claim without evidence is a guess.
  * `not run` / `blocked` is a legitimate state, but shipping through it requires an
    explicit acknowledgement, so the gap is a decision with a name on it rather than
    an oversight.
  * Anything else — including a state this code has never heard of — is a failure. The
    gate never passes on a value it does not understand.
"""
import datetime, json, pathlib, re

HEX64 = re.compile(r'^[0-9a-f]{64}$')
COMMIT = re.compile(r'^[0-9a-f]{40}$')
VERSION = re.compile(r'^\d+\.\d+(\.\d+)?$')
PASSED, NOT_RUN, BLOCKED = 'passed', 'not run', 'blocked'
DEVICE_STATES = (PASSED, NOT_RUN, BLOCKED)
# A checklist item is a verdict, not a run state; both spellings mean "this passed".
PASSING_RESULTS = ('pass', 'passed')
DEFAULT_MAX_AGE_DAYS = 30
# An explicit acknowledgement may excuse an absent outdoor pass, nothing else.
FORGIVABLE = ('DEVICE_ACCEPTANCE_NOT_RUN', 'DEVICE_ACCEPTANCE_BLOCKED', 'DEVICE_ACCEPTANCE_REASON_MISSING')

# The outdoor properties CI cannot reach. Every one of these is a statement about a
# phone in the world, so every one of them needs evidence the host cannot invent.
CHECKLIST = {
    'cold_start_fix': '户外冷启动在 60 秒内取得定位，且落点不漂移',
    'outdoor_record': '户外实走/实骑一段，轨迹与真实路径一致',
    'fog_matches_track': '迷雾揭开范围与真实走过路径一致，无越界揭开',
    'screen_off_recording': '锁屏后持续记录，解锁后轨迹连续无缺口',
    'battery_2h': '连续记录 2 小时的耗电与内存，可接受且无异常退出',
    'resume_after_process_death': '进程被系统杀死后重开，记录恢复且不产生重复点',
    'upgrade_in_place_preserves_history': '覆盖安装新版本后历史足迹与涂色完整保留（项目红线）',
}


class AcceptanceError(ValueError):
    """An acceptance claim that cannot be trusted, carrying every stable reason code."""

    def __init__(self, codes):
        self.codes = tuple(dict.fromkeys(codes))
        super().__init__(self.codes[0])


def record_path(root, version):
    """Where a version's acceptance record must live."""
    return pathlib.Path(root) / 'docs' / 'acceptance' / f'v{version}' / 'checks.json'


def load_record(path):
    """Read a record. A missing file is a failure, never an implicit skip."""
    path = pathlib.Path(path)
    if not path.is_file():
        raise AcceptanceError(['ACCEPTANCE_RECORD_MISSING'])
    try:
        record = json.loads(path.read_text(encoding='utf8'))
    except Exception:
        raise AcceptanceError(['ACCEPTANCE_RECORD_UNREADABLE']) from None
    if not isinstance(record, dict):
        raise AcceptanceError(['ACCEPTANCE_RECORD_NOT_OBJECT'])
    return record


def normalise_state(value):
    """Canonical form of the device state, or `None` when it is not one we understand."""
    if not isinstance(value, str):
        return None
    state = ' '.join(value.strip().lower().replace('_', ' ').split())
    return state if state in DEVICE_STATES else None


def _timestamp(value):
    if not isinstance(value, str) or not value.strip():
        raise AcceptanceError(['DEVICE_ACCEPTANCE_DATE_MISSING'])
    text = value.strip().replace('Z', '+00:00')
    try:
        moment = datetime.datetime.fromisoformat(text)
    except ValueError:
        raise AcceptanceError(['DEVICE_ACCEPTANCE_DATE_MALFORMED']) from None
    # A date without a zone cannot be compared with "now" without guessing an offset.
    if moment.tzinfo is None:
        raise AcceptanceError(['DEVICE_ACCEPTANCE_DATE_WITHOUT_ZONE'])
    return moment


def violations(record, version=None, apk_sha256=None, source_commit=None,
               now=None, max_age_days=DEFAULT_MAX_AGE_DAYS):
    """Every reason this record cannot back a release, in a stable order.

    Pure: no clock beyond `now`, no filesystem. The caller decides what to do with it.
    """
    found = []
    counts = record.get('counts')
    if not isinstance(counts, dict):
        found.append('ACCEPTANCE_COUNTS_MISSING')
    else:
        for name in ('failures', 'errors'):
            value = counts.get(name)
            if not isinstance(value, int) or value != 0:
                found.append('ACCEPTANCE_' + name.upper() + '_NONZERO')
    if 'status' in record and record['status'] != PASSED:
        found.append('ACCEPTANCE_RUN_NOT_PASSED')

    state = normalise_state(record.get('device_acceptance'))
    if state is None:
        found.append('DEVICE_ACCEPTANCE_STATE_UNKNOWN')
        return found
    if state != PASSED:
        # "not run" is honest but still a gap: it must be acknowledged before it ships.
        found.append('DEVICE_ACCEPTANCE_NOT_RUN' if state == NOT_RUN else 'DEVICE_ACCEPTANCE_BLOCKED')
        if not isinstance(record.get('device_acceptance_reason'), str) or not record['device_acceptance_reason'].strip():
            found.append('DEVICE_ACCEPTANCE_REASON_MISSING')
        return found

    device = record.get('device')
    if not isinstance(device, dict):
        found.append('DEVICE_ACCEPTANCE_DEVICE_MISSING')
    else:
        for name in ('model', 'android', 'abi'):
            if not isinstance(device.get(name), str) or not device[name].strip():
                found.append('DEVICE_ACCEPTANCE_DEVICE_' + name.upper() + '_MISSING')
        api = device.get('api')
        if not isinstance(api, int) or isinstance(api, bool) or api < 26:
            found.append('DEVICE_ACCEPTANCE_DEVICE_API_INVALID')
        if isinstance(device.get('abi'), str) and 'arm64' not in device['abi']:
            found.append('DEVICE_ACCEPTANCE_ABI_NOT_ARM64')

    digest = record.get('apk_sha256')
    if not isinstance(digest, str) or not HEX64.match(digest):
        found.append('DEVICE_ACCEPTANCE_APK_MISSING')
    elif apk_sha256 and digest.lower() != apk_sha256.lower():
        # The claim has to be about the bytes that will reach the phone, not a lookalike.
        found.append('DEVICE_ACCEPTANCE_APK_MISMATCH')

    commit = record.get('source_commit')
    if not isinstance(commit, str) or not COMMIT.match(commit):
        found.append('DEVICE_ACCEPTANCE_SOURCE_MISSING')
    elif source_commit and commit != source_commit:
        found.append('DEVICE_ACCEPTANCE_SOURCE_MISMATCH')

    moment = _timestamp(record.get('accepted_at'))
    reference = now or datetime.datetime.now(datetime.timezone.utc)
    if reference.tzinfo is None:
        raise AcceptanceError(['DEVICE_ACCEPTANCE_REFERENCE_WITHOUT_ZONE'])
    age = reference - moment
    if age < datetime.timedelta(days=-1):
        found.append('DEVICE_ACCEPTANCE_DATE_IN_FUTURE')
    if age > datetime.timedelta(days=max_age_days):
        found.append('DEVICE_ACCEPTANCE_STALE')

    checks = record.get('checks')
    if not isinstance(checks, dict):
        found.append('DEVICE_ACCEPTANCE_CHECKLIST_MISSING')
    else:
        for name in CHECKLIST:
            item = checks.get(name)
            if not isinstance(item, dict):
                found.append('DEVICE_ACCEPTANCE_CHECK_' + name.upper() + '_UNRECORDED')
                continue
            if item.get('result') not in PASSING_RESULTS:
                found.append('DEVICE_ACCEPTANCE_CHECK_' + name.upper() + '_NOT_PASSED')
            if not isinstance(item.get('evidence'), str) or not item['evidence'].strip():
                found.append('DEVICE_ACCEPTANCE_CHECK_' + name.upper() + '_EVIDENCE_MISSING')
    return found


def require(record, acknowledged=False, **context):
    """Accept the record or raise. `acknowledged` only ever forgives "not run"/"blocked".

    It never forgives a failed run record: shipping because the outdoor pass is absent is
    a decision, shipping because the tests failed is not.
    """
    found = violations(record, **context)
    state = normalise_state(record.get('device_acceptance'))
    if not found:
        return {'status': PASSED, 'device_acceptance': state}
    if acknowledged and state in (NOT_RUN, BLOCKED):
        remaining = [code for code in found if code not in FORGIVABLE]
        if not remaining:
            return {'status': 'acknowledged', 'device_acceptance': state,
                    'reason': (record.get('device_acceptance_reason') or '').strip()}
        raise AcceptanceError(remaining)
    raise AcceptanceError(found)
