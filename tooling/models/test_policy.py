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

    def test_speech_policy_validation(self):
        policy = copy.deepcopy(self.policy)
        policy['speech'] = [
            {
                'id': 'asr-tinyasr-fr-de',
                'role': 'model',
                'installPath': 'bin/asr/tinyasr/fr-de.tzf',
                'encoding': 'gzip',
                'url': 'https://offline-translator.davidv.dev/asr/1/tinyasr/fr-de.tzf.gz',
                'wire': {'sha256': '1' * 64, 'length': 1024},
                'installed': {'sha256': '2' * 64, 'length': 2048},
                'license': 'GPL-3.0-or-later',
                'provenance': verify.SPEECH_PROVENANCE,
            },
            {
                'id': 'support-asr-silero-vad',
                'role': 'vad',
                'installPath': 'bin/asr/silero_vad.onnx',
                'encoding': 'gzip',
                'url': 'https://offline-translator.davidv.dev/support/1/silero_vad.onnx.gz',
                'wire': {'sha256': '3' * 64, 'length': 512},
                'installed': {'sha256': '4' * 64, 'length': 1024},
                'license': 'MIT',
                'provenance': verify.SPEECH_PROVENANCE,
            },
            {
                'id': 'support-asr-tinylid',
                'role': 'languageIdentifier',
                'installPath': 'bin/asr/tinylid.bin',
                'encoding': 'gzip',
                'url': 'https://offline-translator.davidv.dev/support/1/tinylid.bin.gz',
                'wire': {'sha256': '5' * 64, 'length': 512},
                'installed': {'sha256': '6' * 64, 'length': 1024},
                'license': 'GPL-3.0-or-later',
                'provenance': verify.SPEECH_PROVENANCE,
            },
        ]
        verify.validate(policy)

        bad_mutations = [
            lambda p: p.update(speech='not-a-list'),
            lambda p: p['speech'].append(copy.deepcopy(p['speech'][0])),
            lambda p: p['speech'][0].update(extra=1),
            lambda p: p['speech'][0].update(role='other'),
            lambda p: p['speech'][0].update(encoding='raw'),
            lambda p: p['speech'][0].update(installPath='bin/asr/tinyasr/other.tzf'),
            lambda p: p['speech'][0].update(url='https://example.com/asr/1/tinyasr/fr-de.tzf.gz'),
            lambda p: p['speech'][0].update(url=p['speech'][0]['url'] + '?x=1'),
            lambda p: p['speech'][0].update(license='MIT'),
            lambda p: p['speech'][1].update(license='GPL-3.0-or-later'),
            lambda p: p['speech'][0].update(provenance='unknown'),
            lambda p: p['speech'][2].update(installPath='../escape'),
            lambda p: p['speech'][0]['wire'].update(length=10),
        ]
        for mutate in bad_mutations:
            with self.subTest(mutate=mutate):
                mutated = copy.deepcopy(policy)
                mutate(mutated)
                with self.assertRaises(ValueError):
                    verify.validate(mutated)

    def test_speech_index_matches_bundled_policy(self):
        bundled = verify.load(ROOT / 'app/src/hardened/assets/model-policy.json')
        speech_index = json.loads((ROOT / 'tooling/models/speech-index.json').read_text(encoding='utf-8'))
        self.assertEqual(set(speech_index['assets'].keys()), {item['id'] for item in bundled['speech']})


if __name__ == '__main__': unittest.main()
