import copy
import json
import unittest
from pathlib import Path
import verify

ROOT = Path(__file__).resolve().parents[2]


class PolicyTest(unittest.TestCase):
    def setUp(self):
        self.policy = verify.load(ROOT / 'docs/models/prototype-candidate.json')

    def reject(self, mutate):
        policy = copy.deepcopy(self.policy)
        mutate(policy)
        with self.assertRaises(ValueError):
            verify.validate(policy)

    def test_positive(self):
        verify.validate(self.policy)
        verify.load(ROOT / 'app/src/hardened/assets/model-policy.json')

    def test_rejects_unsafe_authority(self):
        changes = [
            lambda p: p['packs'].append(copy.deepcopy(p['packs'][0])),
            lambda p: p['packs'][0].update(id='../escape'),
            lambda p: p['packs'][0].update(engine='other'),
            lambda p: p['packs'][0].update(destination='/tmp'),
            lambda p: p['packs'][0]['assets'][1].update(role='model'),
            lambda p: p['packs'][0]['assets'][1].update(id=p['packs'][0]['assets'][0]['id']),
            lambda p: p['packs'][0]['assets'][0].update(role=[]),
            lambda p: p['packs'][0]['assets'][0].update(encoding='zip'),
            lambda p: p['packs'][0]['assets'][0].update(members=[]),
            lambda p: p['packs'][0]['assets'][0].update(url='\n'+p['packs'][0]['assets'][0]['url']),
            lambda p: p['packs'][0]['assets'][0].update(url='https://example.com/file'),
            lambda p: p['packs'][0]['assets'][0].update(url=p['packs'][0]['assets'][0]['url'].split('?')[0]+'?generation=0'),
            lambda p: p['packs'][0]['assets'][0].update(url=p['packs'][0]['assets'][0]['url'].split('?')[0]+'?generation=9223372036854775808'),
            lambda p: p['packs'][0]['assets'][1].update(url=p['packs'][0]['assets'][0]['url']),
            lambda p: p['packs'][0]['assets'][1].update(url=p['packs'][0]['assets'][0]['url']+'#'),
            lambda p: p['packs'][0]['assets'][1].update(url=p['packs'][0]['assets'][0]['url'].replace('https:', 'HTTPS:')),
            lambda p: p['packs'][0]['assets'][0]['wire'].update(length=True),
            lambda p: p['packs'][0]['assets'][0]['wire'].update(sha256='0'*63),
            lambda p: p['packs'][0]['assets'].pop(),
        ]
        for change in changes:
            with self.subTest(change=change): self.reject(change)

    def test_repeated_url_commitments(self):
        policy = copy.deepcopy(self.policy)
        model, shortlist = policy['packs'][0]['assets'][:2]
        for field in ('url', 'wire', 'encoding', 'installed'):
            shortlist[field] = copy.deepcopy(model[field])
        verify.validate(policy)
        for field, value in (('encoding', 'raw'), ('installed', {'sha256': '0' * 64, 'length': 1})):
            changed = copy.deepcopy(policy)
            changed['packs'][0]['assets'][1][field] = value
            if field == 'encoding':
                changed['packs'][0]['assets'][1]['installed'] = copy.deepcopy(model['wire'])
            with self.subTest(field=field), self.assertRaises(ValueError):
                verify.validate(changed)

    def test_duplicate_keys_rejected(self):
        with self.assertRaises(ValueError):
            json.loads('{"version":1,"version":1,"packs":[]}', object_pairs_hook=verify.pairs)

    def test_mirror_pack_supports_script_tag_and_split_vocabulary(self):
        pack = self.policy['packs'][0]
        pack.update(source='en', target='zh-Hant')
        vocabulary = pack['assets'][-1]
        vocabulary.update(role='source-vocabulary')
        pack['assets'].append(dict(vocabulary, id='target-vocab', role='target-vocabulary'))
        for asset in pack['assets']:
            asset.update(
                url=f"https://offline-translator.davidv.dev/translation/1/models/en-zh_hant/{asset['role']}.gz",
                license='NOASSERTION',
                provenance='offline-translator-gcs-models',
            )
        verify.validate(self.policy)
        self.reject(lambda p: p['packs'][0].update(target='zh_hant'))
        self.reject(lambda p: p['packs'][0]['assets'].pop())
        self.reject(lambda p: p['packs'][0]['assets'][2].update(role='vocabulary'))
        self.reject(lambda p: p['packs'][0]['assets'][0].update(license='MPL-2.0'))
        self.reject(lambda p: p['packs'][0]['assets'][0].update(url=vocabulary['url'] + '?redirect=1'))


if __name__ == '__main__': unittest.main()
