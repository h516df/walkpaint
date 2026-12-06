#!/usr/bin/env python3
"""Prove the signing identity this branch would use is the one that signed the last public release.

Read-only by construction: it downloads an APK that is already public, asks
`apksigner` which certificate signed it, and compares that with the identity file.
No environment, no secret and no keystore is touched, so this can run on every pull
request without granting a branch access to signing material.

Exits 0 when the identity matches the published release, 1 when it cannot be
proven, and 0 with `skipped` when the repository has no published release yet.
"""
import argparse, hashlib, json, os, pathlib, sys, tempfile, urllib.error, urllib.request

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import signing_anchor as anchor
from sign_apk import tools, run


def api(url, accept, token=None):
    headers = {'Accept': accept, 'User-Agent': 'walkpaint-signing-anchor'}
    if token:
        headers['Authorization'] = 'Bearer ' + token
    request = urllib.request.Request(url, headers=headers)
    return urllib.request.urlopen(request, timeout=60)


def latest_release(repo, token=None):
    with api(f'https://api.github.com/repos/{repo}/releases/latest', 'application/vnd.github+json', token) as response:
        return json.loads(response.read().decode('utf8'))


def download(asset, destination, token=None):
    with api(asset['url'], 'application/octet-stream', token) as response, open(destination, 'wb') as target:
        while True:
            block = response.read(1024 * 1024)
            if not block:
                break
            target.write(block)
    return destination


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--identity', type=pathlib.Path, default=pathlib.Path(__file__).resolve().parent.parent / 'release/signing-identity.json')
    parser.add_argument('--repo', default=None)
    parser.add_argument('--tag', default=None, help='Published tag to anchor against; defaults to the latest release')
    parser.add_argument('--apk', type=pathlib.Path, default=None, help='Verify a local APK instead of downloading one')
    parser.add_argument('--report', type=pathlib.Path, default=None)
    args = parser.parse_args()
    token = os.environ.get('GITHUB_TOKEN') or os.environ.get('GH_TOKEN')
    try:
        identity = anchor.load_identity(args.identity)
        repo = args.repo or identity['repository']
        receipt = {'identity': str(args.identity), 'repository': repo}
        with tempfile.TemporaryDirectory(prefix='signing-anchor-') as folder:
            if args.apk:
                apk, tag = pathlib.Path(args.apk), args.tag
                receipt['source'] = 'local'
            else:
                try:
                    release = latest_release(repo, token) if not args.tag else latest_release_by_tag(repo, args.tag, token)
                except urllib.error.HTTPError as error:
                    if error.code == 404:
                        receipt.update(status='skipped', reason='NO_PUBLISHED_RELEASE')
                        print(json.dumps(receipt, sort_keys=True))
                        return 0
                    if error.code in (403, 429):
                        # The anonymous API shares an egress quota, so a limit is not evidence
                        # about the key either way. Say so instead of looking like a mismatch.
                        raise anchor.AnchorError('PUBLISHED_RELEASE_UNREADABLE_RATE_LIMIT_SET_GITHUB_TOKEN') from None
                    raise anchor.AnchorError('PUBLISHED_RELEASE_UNREADABLE_' + str(error.code)) from None
                asset = anchor.select_asset(release.get('assets') or [])
                apk, tag = download(asset, pathlib.Path(folder) / 'published.apk', token), release['tag_name']
                receipt.update(source='release', asset=asset['name'])
            digest = hashlib.sha256(apk.read_bytes()).hexdigest()
            _, _, signer, java = tools()
            certificates = anchor.parse_certificates(run([java, '-jar', signer, 'verify', '--print-certs', apk]).stdout)
            anchor.check_certificate(identity, certificates)
            if tag:
                anchor.check_publication_record(identity, tag, digest)
            receipt.update(status='verified', tag=tag, apkSha256=digest, certificateSha256=sorted(certificates)[0],
                           publishedTag=identity['publishedTag'], publishedApkSha256=identity['publishedApkSha256'])
        if args.report:
            args.report.parent.mkdir(parents=True, exist_ok=True)
            args.report.write_text(json.dumps(receipt, indent=2, sort_keys=True) + '\n', encoding='utf8')
        print(json.dumps(receipt, sort_keys=True))
        return 0
    except (anchor.AnchorError, ValueError) as error:
        # Reason codes only: never echo certificate material or tool output.
        print(json.dumps({'status': 'failed', 'reason': str(error)}, sort_keys=True))
        return 1


def latest_release_by_tag(repo, tag, token=None):
    with api(f'https://api.github.com/repos/{repo}/releases/tags/{tag}', 'application/vnd.github+json', token) as response:
        return json.loads(response.read().decode('utf8'))


if __name__ == '__main__':
    raise SystemExit(main())
