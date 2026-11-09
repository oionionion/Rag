#!/usr/bin/env python3
"""Run an existing isolated DocMind stack; never install or change data stores."""
from pathlib import Path
import os
import subprocess
import sys

REPO = Path(__file__).resolve().parents[1]
COMMANDS = {'start', 'stop', 'status', 'infra', 'apps', 'build', 'restart-backend'}


def main(argv=None):
    args = sys.argv[1:] if argv is None else argv
    if len(args) != 1 or args[0] not in COMMANDS:
        print('Usage: run-local.py [' + '|'.join(sorted(COMMANDS)) + ']', file=sys.stderr)
        return 2
    # Keep the existing dependency/data directory; allow a different isolated setup.
    home = Path(os.environ.get('DOCMIND_LOCAL_HOME', '/mnt/e/dev/PaiSmart')).expanduser()
    launcher = home / 'docmind.py'
    if not launcher.is_file():
        print(f'DocMind local launcher not found: {launcher}. '
              'Set DOCMIND_LOCAL_HOME to an existing installation; '
              'see 本地运行说明.md for manual setup.', file=sys.stderr)
        return 1
    env = os.environ.copy()
    env['DOCMIND_REPO'] = str(REPO)
    return subprocess.run([sys.executable, str(launcher), args[0]], env=env, check=False).returncode


if __name__ == '__main__':
    sys.exit(main())
