"""Product naming and relocation regressions. No service/model calls are made."""
import contextlib
import importlib.util
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET

REPO = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location('docmind_local', REPO / 'scripts/run-local.py')
LOCAL = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(LOCAL)


class DocMindIdentityTest(unittest.TestCase):
    def test_frontend_identity_matches_resume_name(self):
        package = json.loads((REPO / 'frontend/package.json').read_text())
        self.assertEqual(package['name'], 'docmind')
        self.assertEqual(package['description'], 'DocMind — 个人知识库助手')
        self.assertIn('VITE_APP_TITLE=DocMind — 个人知识库助手', (REPO / 'frontend/.env').read_text())
        # The upstream author must not be erased by product renaming.
        self.assertEqual(package['author']['name'], 'PaiSmart')

    def test_no_obsolete_public_branding_in_frontend_source(self):
        for pattern in ('*.vue', '*.ts'):
            for path in (REPO / 'frontend/src').rglob(pattern):
                text = path.read_text()
                for obsolete in ('DocPilot', '派聪明', '团队知识库助手', 'paicli'):
                    with self.subTest(path=str(path.relative_to(REPO)), obsolete=obsolete):
                        self.assertNotIn(obsolete, text)

    def test_maven_and_launchers_use_same_artifact(self):
        pom = ET.parse(REPO / 'pom.xml').getroot()
        ns = {'p': 'http://maven.apache.org/POM/4.0.0'}
        artifact = pom.findtext('p:artifactId', namespaces=ns)
        version = pom.findtext('p:version', namespaces=ns)
        self.assertEqual(artifact, 'docmind')
        jar = f'{artifact}-{version}.jar'
        for name in ('scripts/deploy_release.py', 'scripts/deploy_remote.py', 'launch.sh.example'):
            with self.subTest(path=name):
                self.assertIn(jar, (REPO / name).read_text())

    def test_storage_prefix_stays_compatible(self):
        self.assertIn('VITE_STORAGE_PREFIX=PaiSmart_', (REPO / 'frontend/.env').read_text())

    def test_invalid_command_does_not_launch_anything(self):
        with patch.object(LOCAL.subprocess, 'run') as run, contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(LOCAL.main(['not-a-command']), 2)
            run.assert_not_called()

    def test_missing_installation_reports_actionable_error(self):
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, {'DOCMIND_LOCAL_HOME': directory}):
            output = io.StringIO()
            with contextlib.redirect_stderr(output):
                self.assertEqual(LOCAL.main(['status']), 1)
            self.assertIn('DOCMIND_LOCAL_HOME', output.getvalue())

    def test_relocated_repo_is_forwarded_even_from_another_cwd(self):
        with tempfile.TemporaryDirectory(prefix='docmind local ') as directory:
            home = Path(directory)
            (home / 'docmind.py').write_text(
                'import json, os, sys\n'
                'from pathlib import Path\n'
                'Path(__file__).with_name("actual.json").write_text(json.dumps('
                '{"repo": os.environ["DOCMIND_REPO"], "command": sys.argv[1]}))\n'
                'sys.exit(7)\n')
            env = os.environ | {'DOCMIND_LOCAL_HOME': directory, 'DOCMIND_REPO': '/stale/project/path'}
            result = subprocess.run([os.sys.executable, str(REPO / 'scripts/run-local.py'), 'status'],
                                    env=env, cwd=directory, check=False)
            self.assertEqual(result.returncode, 7)
            self.assertEqual(json.loads((home / 'actual.json').read_text()),
                             {'repo': str(REPO), 'command': 'status'})


if __name__ == '__main__':
    unittest.main()
