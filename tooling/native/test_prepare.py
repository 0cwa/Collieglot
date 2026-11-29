import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

import prepare


class PreparationTest(unittest.TestCase):
    def run_git(self, repo, *args):
        return subprocess.check_output(['git', '-c', 'commit.gpgsign=false', '-c', 'user.name=Fixture',
            '-c', 'user.email=fixture@example.invalid', *args], cwd=repo).decode().strip()

    def repository(self, path):
        path.mkdir()
        self.run_git(path, 'init', '-q')
        (path / 'file').write_text('base\n')
        self.run_git(path, 'add', 'file')
        self.run_git(path, 'commit', '-qm', 'fixture')
        return self.run_git(path, 'rev-parse', 'HEAD'), self.run_git(path, 'rev-parse', 'HEAD^{tree}')

    def test_nested_gitlinks_patch_and_stale_output(self):
        with tempfile.TemporaryDirectory(dir=os.environ.get('TMPDIR')) as temp:
            root = Path(temp)
            leaf = root / 'leaf'; leaf_commit, leaf_tree = self.repository(leaf)
            (leaf / 'file').write_text('leaf patched\n')
            leaf_patch = subprocess.check_output(['git', 'diff'], cwd=leaf)
            (root / 'leaf.patch').write_bytes(leaf_patch)
            self.run_git(leaf, 'add', 'file'); leaf_result = self.run_git(leaf, 'write-tree')
            middle = root / 'middle'; self.repository(middle)
            self.run_git(middle, 'update-index', '--add', '--cacheinfo', f'160000,{leaf_commit},leaf')
            self.run_git(middle, 'commit', '-qm', 'link')
            middle_commit = self.run_git(middle, 'rev-parse', 'HEAD'); middle_tree = self.run_git(middle, 'rev-parse', 'HEAD^{tree}')
            source = root / 'source'; self.repository(source)
            self.run_git(source, 'update-index', '--add', '--cacheinfo', f'160000,{middle_commit},middle')
            self.run_git(source, 'commit', '-qm', 'link')
            commit = self.run_git(source, 'rev-parse', 'HEAD'); tree = self.run_git(source, 'rev-parse', 'HEAD^{tree}')
            (source / 'file').write_text('patched\n')
            patch = subprocess.check_output(['git', 'diff'], cwd=source)
            (root / 'change.patch').write_bytes(patch)
            self.run_git(source, 'add', 'file'); result = self.run_git(source, 'write-tree')
            spec = {'url': str(source), 'commit': commit, 'tree': tree, 'patch': 'change.patch', 'patch_sha256': hashlib.sha256(patch).hexdigest(), 'result_tree': result, 'gitlinks': {
                'middle': {'url': str(middle), 'commit': middle_commit, 'tree': middle_tree},
                'middle/leaf': {'url': str(leaf), 'commit': leaf_commit, 'tree': leaf_tree, 'patch': 'leaf.patch', 'patch_sha256': hashlib.sha256(leaf_patch).hexdigest(), 'result_tree': leaf_result}}}
            manifest = root / 'manifest.json'; manifest.write_text(json.dumps({'fixture': spec}))
            output = root / 'output'
            prepare.prepare(manifest, 'fixture', output)
            wrong = json.loads(manifest.read_text())
            wrong['fixture']['gitlinks']['middle']['commit'] = leaf_commit
            manifest.write_text(json.dumps(wrong))
            with self.assertRaises((ValueError, subprocess.CalledProcessError)):
                prepare.prepare(manifest, 'fixture', root / 'wrong-output')
            manifest.write_text(json.dumps({'fixture': spec}))
            self.assertEqual((output / 'file').read_text(), 'patched\n')
            self.assertEqual((output / 'middle/leaf/file').read_text(), 'leaf patched\n')
            prepare.prepare(manifest, 'fixture', output)
            (root / 'change.patch').write_bytes(b'changed')
            with self.assertRaises(ValueError): prepare.prepare(manifest, 'fixture', output)
            self.assertEqual((output / 'file').read_text(), 'patched\n')
            (root / 'change.patch').write_bytes(patch)
            (output / 'middle/leaf/file').write_text('changed\n')
            with self.assertRaises(ValueError): prepare.prepare(manifest, 'fixture', output)
            (output / 'middle/leaf/file').write_text('leaf patched\n')
            (output / 'unexpected').write_text('unexpected')
            with self.assertRaises(ValueError): prepare.prepare(manifest, 'fixture', output)
            (output / 'unexpected').unlink()
            (source / 'file').write_text('new revision\n')
            self.run_git(source, 'add', 'file'); self.run_git(source, 'commit', '-qm', 'new revision')
            new = json.loads(json.dumps(spec))
            new['commit'] = self.run_git(source, 'rev-parse', 'HEAD')
            new['tree'] = new['result_tree'] = self.run_git(source, 'rev-parse', 'HEAD^{tree}')
            del new['patch']; del new['patch_sha256']
            bad = json.loads(json.dumps(new))
            bad['patch'] = 'bad.patch'; bad['patch_sha256'] = hashlib.sha256(b'not a patch').hexdigest()
            (root / 'bad.patch').write_bytes(b'not a patch')
            manifest.write_text(json.dumps({'fixture': bad}))
            with self.assertRaises(subprocess.CalledProcessError): prepare.prepare(manifest, 'fixture', output)
            self.assertEqual((output / 'file').read_text(), 'patched\n')
            manifest.write_text(json.dumps({'fixture': new}))
            (output / 'file').write_text('tampered\n')
            with self.assertRaises(ValueError): prepare.prepare(manifest, 'fixture', output)
            (output / 'file').write_text('patched\n')
            prepare.prepare(manifest, 'fixture', output)
            self.assertEqual((output / 'file').read_text(), 'new revision\n')
            receipt = root / '.output.receipt.json'
            receipt.unlink()
            prepare.prepare(manifest, 'fixture', output)
            self.assertTrue(receipt.exists())
            receipt.unlink()
            (output / 'file').write_text('stale without receipt\n')
            with self.assertRaisesRegex(ValueError, 'has no receipt'):
                prepare.prepare(manifest, 'fixture', output)
            self.assertEqual((output / 'file').read_text(), 'stale without receipt\n')
            (output / 'file').write_text('new revision\n')
            prepare.prepare(manifest, 'fixture', output)
            # Simulate interruption after writing the update intent and moving the old tree.
            backup = root / '.output.previous'
            prepare.receipt_write(receipt, {'current': new, 'pending': spec})
            output.rename(backup)
            manifest.write_text(json.dumps({'fixture': spec}))
            prepare.prepare(manifest, 'fixture', output)
            self.assertEqual((output / 'file').read_text(), 'patched\n')
            self.assertFalse(backup.exists())

            # A new output may already be published when old-tree deletion stops.
            backup.mkdir()
            (backup / 'file').write_text('remaining old entry\n')
            prepare.receipt_write(receipt, {'current': new, 'pending': spec})
            prepare.prepare(manifest, 'fixture', output)
            self.assertEqual((output / 'file').read_text(), 'patched\n')
            self.assertFalse(backup.exists())
            self.assertNotIn('pending', json.loads(receipt.read_text()))


if __name__ == '__main__':
    unittest.main()
