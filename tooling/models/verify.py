#!/usr/bin/env python3
"""Validate the bundled v1 model policy; never consult a remote catalog."""
import json
import re
import sys
from pathlib import Path
from urllib.parse import urlsplit

ID = re.compile(r'[a-z0-9]+(?:-[a-z0-9]+)*\Z')
HASH = re.compile(r'[0-9a-f]{64}\Z')
LANGUAGE = re.compile(r'[a-z]{2,3}(-[A-Z][a-z]{3})?(-([A-Z]{2}|[0-9]{3}))?(-([a-z0-9]{5,8}|[0-9][a-z0-9]{3}))*')
SHARED_ROLES = {'model', 'shortlist', 'vocabulary'}
SPLIT_ROLES = {'model', 'shortlist', 'source-vocabulary', 'target-vocabulary'}
ENGINE = 'slimt-intgemm-alpha-v1'
MIRROR_PROVENANCE = (
    'offline-translator-gcs-models',
    'offline-translator-upstream-previous',
    'offline-translator-custom-models',
)


def fail(message):
    raise ValueError(message)


def pairs(items):
    result = {}
    for key, value in items:
        if key in result:
            fail('duplicate JSON key: ' + key)
        result[key] = value
    return result


def fields(value, keys):
    if not isinstance(value, dict) or set(value) != set(keys):
        fail('missing or unknown fields')


def identifier(value):
    if not isinstance(value, str) or not ID.fullmatch(value) or len(value) > 80:
        fail('unsafe identifier')


def blob(value):
    fields(value, ('sha256', 'length'))
    if not isinstance(value['sha256'], str) or not HASH.fullmatch(value['sha256']):
        fail('invalid digest')
    if type(value['length']) is not int or not 0 < value['length'] <= 2**31 - 1:
        fail('invalid length')


def validate(policy):
    fields(policy, ('version', 'packs'))
    if type(policy['version']) is not int or policy['version'] != 1 or not isinstance(policy['packs'], list):
        fail('unsupported policy')
    pack_ids, asset_ids, directions = set(), set(), set()
    urls = {}
    for pack in policy['packs']:
        fields(pack, ('id', 'source', 'target', 'engine', 'assets'))
        identifier(pack['id'])
        for key in ('source', 'target'):
            tag = pack[key]
            if (not isinstance(tag, str) or len(tag) > 35 or not LANGUAGE.fullmatch(tag) or
                tag.split('-')[0] in ('iw', 'in', 'ji', 'und')):
                fail('invalid language tag')
        if pack['id'] in pack_ids or (pack['source'], pack['target']) in directions or pack['source'] == pack['target']:
            fail('duplicate pack or direction')
        pack_ids.add(pack['id']); directions.add((pack['source'], pack['target']))
        if pack['engine'] != ENGINE or not isinstance(pack['assets'], list):
            fail('incompatible engine')
        roles = set()
        for asset in pack['assets']:
            fields(asset, ('id', 'role', 'encoding', 'url', 'wire', 'installed', 'license', 'provenance'))
            identifier(asset['id'])
            if (asset['id'] in asset_ids or not isinstance(asset['role'], str) or
                asset['role'] not in SHARED_ROLES | SPLIT_ROLES or asset['role'] in roles):
                fail('duplicate asset or ambiguous role')
            asset_ids.add(asset['id']); roles.add(asset['role'])
            if asset['encoding'] not in ('gzip', 'raw'):
                fail('unsupported encoding')
            blob(asset['wire']); blob(asset['installed'])
            if asset['encoding'] == 'raw' and asset['wire'] != asset['installed']:
                fail('raw bytes must match')
            if asset['encoding'] == 'gzip' and asset['wire']['length'] < 20:
                fail('invalid gzip length')
            url = asset['url']
            if not isinstance(url, str) or any(ord(c) < 33 or ord(c) > 126 for c in url):
                fail('invalid URL')
            parsed = urlsplit(url)
            if (url != parsed.geturl() or parsed.scheme != 'https' or parsed.fragment or
                any(part in ('', '.', '..') for part in parsed.path.split('/')[1:]) or
                not re.fullmatch(r'/[A-Za-z0-9._/-]+', parsed.path)):
                fail('unapproved origin')
            if parsed.netloc == 'storage.googleapis.com':
                if (not parsed.path.startswith('/moz-fx-translations-data--303e-prod-translations-data/models/') or
                    not re.fullmatch(r'generation=[1-9][0-9]{0,18}', parsed.query) or
                    int(parsed.query[11:]) > 2**63 - 1):
                    fail('unapproved GCS object')
                if asset['license'] != 'MPL-2.0' or asset['provenance'] != 'mozilla-archive-e7957fc':
                    fail('unknown archive license or provenance')
            elif parsed.netloc == 'offline-translator.davidv.dev':
                if parsed.query or not re.fullmatch(r'/translation/1/models/[a-z_]+-[a-z_]+/[A-Za-z0-9._/-]+\.gz', parsed.path):
                    fail('unapproved mirror object')
                if asset['encoding'] != 'gzip' or asset['license'] != 'NOASSERTION' or asset['provenance'] not in MIRROR_PROVENANCE:
                    fail('unknown mirror license, provenance or encoding')
            else:
                fail('unapproved origin')
            commitment = (asset['wire'], asset['encoding'], asset['installed'])
            if url in urls and urls[url] != commitment:
                fail('conflicting URL commitments')
            urls[url] = commitment
        if roles not in (SHARED_ROLES, SPLIT_ROLES):
            fail('incomplete pack')
    return policy


def load(path):
    with Path(path).open(encoding='utf-8') as stream:
        return validate(json.load(stream, object_pairs_hook=pairs, parse_constant=lambda _: fail('invalid number')))


if __name__ == '__main__':
    try:
        load(sys.argv[1])
    except (ValueError, OSError, IndexError) as error:
        print('policy rejected:', error, file=sys.stderr)
        sys.exit(1)
    print('policy valid')
