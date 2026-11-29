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
            lambda p: p['packs'][0]['assets'][0]['wire'].update(length=True),
            lambda p: p['packs'][0]['assets'][0]['wire'].update(sha256='0'*63),
            lambda p: p['packs'][0]['assets'].pop(),
        ]
        for change in changes:
            with self.subTest(change=change): self.reject(change)

    def test_duplicate_keys_rejected(self):
        with self.assertRaises(ValueError):
            json.loads('{"version":1,"version":1,"packs":[]}', object_pairs_hook=verify.pairs)


if __name__ == '__main__': unittest.main()
