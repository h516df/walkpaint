#!/usr/bin/env python3
"""Fail-closed anchor for the original signing identity.

`release/signing-identity.json` sits on the same branch as the code that trusts it,
so an assertion that only compares that file with itself cannot tell an unchanged
key from a silently replaced one: edit the certificate digest, supply a fresh
keystore, and every existing check stays green while installed phones lose the
ability to upgrade.

The anchor closes that by pinning the value to bytes that are already public. An
APK that was published before this change carries the certificate it was signed
with; matching against it means replacing the key also requires replacing a public
release, which leaves a trace, instead of editing one JSON file quietly.

Nothing here reads a keystore, a password or a private key: the module only ever
compares identities that are already published.
"""
import json, pathlib, re

CERT = 'certificateSha256'
HEX64 = re.compile(r'^[0-9a-f]{64}$')
TAG = re.compile(r'^v\d+\.\d+$')
PACKAGE = re.compile(r'^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+$')
REPOSITORY = re.compile(r'^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$')
SIGNER = re.compile(r'Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})')
REQUIRED = ('certificateSha256', 'alias', 'schemaVersion', 'repository', 'packageName', 'publishedTag', 'publishedApkSha256')


class AnchorError(ValueError):
    """A signing identity that cannot be trusted, with a stable reason code."""


def load_identity(path):
    """Read and structurally validate the identity. Fails closed on anything odd."""
    try:
        identity = json.loads(pathlib.Path(path).read_text(encoding='utf8'))
    except Exception:
        raise AnchorError('SIGNING_IDENTITY_UNREADABLE') from None
    if not isinstance(identity, dict):
        raise AnchorError('SIGNING_IDENTITY_NOT_OBJECT')
    for name in REQUIRED:
        if name not in identity:
            raise AnchorError('SIGNING_IDENTITY_MISSING_' + name.upper())
    if identity['schemaVersion'] != 1:
        raise AnchorError('SIGNING_IDENTITY_SCHEMA_UNSUPPORTED')
    if not isinstance(identity[CERT], str) or not HEX64.match(identity[CERT]):
        raise AnchorError('SIGNING_IDENTITY_CERTIFICATE_MALFORMED')
    if not isinstance(identity['publishedApkSha256'], str) or not HEX64.match(identity['publishedApkSha256']):
        raise AnchorError('SIGNING_IDENTITY_PUBLISHED_APK_MALFORMED')
    if not isinstance(identity['publishedTag'], str) or not TAG.match(identity['publishedTag']):
        raise AnchorError('SIGNING_IDENTITY_PUBLISHED_TAG_MALFORMED')
    if not isinstance(identity['packageName'], str) or not PACKAGE.match(identity['packageName']):
        raise AnchorError('SIGNING_IDENTITY_PACKAGE_MALFORMED')
    if not isinstance(identity['repository'], str) or not REPOSITORY.match(identity['repository']):
        raise AnchorError('SIGNING_IDENTITY_REPOSITORY_MALFORMED')
    if not isinstance(identity['alias'], str) or not identity['alias']:
        raise AnchorError('SIGNING_IDENTITY_ALIAS_EMPTY')
    return identity


def parse_certificates(text):
    """Every signer certificate digest in `apksigner verify --print-certs` output."""
    found = {match.lower() for match in SIGNER.findall(text)}
    if not found:
        raise AnchorError('SIGNED_APK_CERTIFICATE_UNREADABLE')
    return found


def check_certificate(identity, certificates):
    """The published APK must be signed by exactly the identity the repository claims."""
    expected = identity[CERT].lower()
    if certificates != {expected}:
        # A different or additional signer means the key that signed past releases is
        # not the key this branch would sign the next one with. Refuse before signing.
        raise AnchorError('SIGNING_ANCHOR_MISMATCH')
    return expected


def check_publication_record(identity, tag, apk_sha256):
    """The recorded publication must be the one actually published, or the record is drift.

    Two stale fields are worse than none: they look like history while nothing reads
    them. Here they are read on every run, so a release that forgets to update them is
    visible immediately instead of during a recovery.
    """
    if tag != identity['publishedTag']:
        raise AnchorError('SIGNING_RECORD_TAG_DRIFT')
    if apk_sha256.lower() != identity['publishedApkSha256'].lower():
        raise AnchorError('SIGNING_RECORD_APK_DRIFT')
    return tag


def select_asset(assets):
    """The single phone APK a release publishes, preferring the ARM64 build.

    Releases are the only place the anchor can learn the published certificate from,
    so picking the file has to be deterministic rather than "whatever came first".
    """
    apks = [asset for asset in assets if str(asset.get('name', '')).endswith('.apk')]
    if not apks:
        raise AnchorError('PUBLISHED_RELEASE_HAS_NO_APK')
    preferred = [asset for asset in apks if 'arm64' in str(asset['name']).lower()]
    chosen = preferred or apks
    if len(chosen) != 1:
        raise AnchorError('PUBLISHED_RELEASE_AMBIGUOUS_APK')
    return chosen[0]
