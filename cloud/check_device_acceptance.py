#!/usr/bin/env python3
"""Gate a release on the device acceptance record for the version being published.

Read-only: it reads `docs/acceptance/v<version>/checks.json` and, when asked, hashes an
APK that is already staged locally. It never talks to a device, a keystore or the network.

Exits 0 when the record backs this release (or the absence is explicitly acknowledged),
1 when it does not. The JSON on stdout is the receipt kept as a build artifact.
"""
import argparse, datetime, hashlib, json, pathlib, re, sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import device_acceptance as acceptance

ROOT = pathlib.Path(__file__).resolve().parents[1]
GRADLE = ROOT / 'app' / 'build.gradle.kts'
VERSION_NAME = re.compile(r'versionName\s*=\s*"([^"]+)"')


def version_from_gradle(path=GRADLE):
    """The released version, read from the same file that stamps the APK."""
    match = VERSION_NAME.search(pathlib.Path(path).read_text(encoding='utf8'))
    if not match:
        raise acceptance.AcceptanceError(['VERSION_UNREADABLE'])
    return match.group(1)


def apk_digest(path):
    digest = hashlib.sha256()
    with open(path, 'rb') as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b''):
            digest.update(block)
    return digest.hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=pathlib.Path, default=ROOT)
    parser.add_argument('--version', default=None, help='Defaults to versionName in app/build.gradle.kts')
    parser.add_argument('--apk', type=pathlib.Path, default=None, help='Bind the claim to these exact bytes')
    parser.add_argument('--source-commit', default=None, help='Bind the claim to the commit under release')
    parser.add_argument('--max-age-days', type=int, default=acceptance.DEFAULT_MAX_AGE_DAYS)
    parser.add_argument('--acknowledge-unverified-device', action='store_true',
                        help='Ship with the outdoor pass recorded as not run; the gap becomes a decision')
    parser.add_argument('--now', default=None, help='ISO instant to compare freshness against')
    parser.add_argument('--report', type=pathlib.Path, default=None)
    parser.add_argument('--template', action='store_true', help='Print a checklist skeleton to fill in by hand')
    args = parser.parse_args()
    version = args.version
    try:
        version = version or version_from_gradle(pathlib.Path(args.root) / 'app' / 'build.gradle.kts')
        if not acceptance.VERSION.match(version):
            raise acceptance.AcceptanceError(['VERSION_MALFORMED'])
        if args.template:
            print(json.dumps(template(version), indent=2, ensure_ascii=False) + '\n')
            return 0
        record = acceptance.load_record(acceptance.record_path(args.root, version))
        now = datetime.datetime.fromisoformat(args.now.replace('Z', '+00:00')) if args.now else None
        decision = acceptance.require(
            record,
            acknowledged=args.acknowledge_unverified_device,
            version=version,
            apk_sha256=apk_digest(args.apk) if args.apk else None,
            source_commit=args.source_commit,
            now=now,
            max_age_days=args.max_age_days,
        )
        receipt = {'status': decision['status'], 'version': version,
                   'device_acceptance': decision['device_acceptance'],
                   'record': str(acceptance.record_path(args.root, version))}
        if decision.get('reason'):
            receipt['acknowledgedReason'] = decision['reason']
        if args.apk:
            receipt['apkSha256'] = apk_digest(args.apk)
        code = 0
    except acceptance.AcceptanceError as error:
        receipt = {'status': 'failed', 'reason': error.codes[0], 'codes': list(error.codes),
                   'version': version or 'unknown'}
        code = 1
    if args.report:
        args.report.parent.mkdir(parents=True, exist_ok=True)
        args.report.write_text(json.dumps(receipt, indent=2, ensure_ascii=False, sort_keys=True) + '\n', encoding='utf8')
    print(json.dumps(receipt, ensure_ascii=False, sort_keys=True))
    return code


def template(version):
    """A record skeleton whose untouched fields cannot pass by accident.

    `device_acceptance` is deliberately not one of the three real states: a skeleton that
    nobody filled in must fail the gate even when the pipeline is told to acknowledge an
    unverified device.
    """
    return {
        'source_commit': '<提交哈希>',
        'counts': {'tests': 0, 'failures': 0, 'errors': 0, 'skipped': 0},
        'status': 'passed',
        'device_acceptance': 'unset',
        'device_acceptance_reason': '<为什么还没在真机上验>',
        'device': {'model': '<机型>', 'android': '<Android 版本>', 'api': 36, 'abi': 'arm64-v8a'},
        'apk_sha256': '<实际安装的包摘要>',
        'accepted_at': '<ISO 时间，带时区>',
        'checks': {name: {'result': 'fail', 'evidence': ''} for name in acceptance.CHECKLIST},
    }


if __name__ == '__main__':
    raise SystemExit(main())
