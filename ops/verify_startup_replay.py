"""Verify exact suppression replay, protected startup and atomic fencing with disposable fixtures."""
import os
from pathlib import Path
import subprocess
import sys

env = {**os.environ, 'RR_REPLAY_TESTS': '1'}
sys.exit(subprocess.run([sys.executable, str(Path(__file__).with_name('verify_private_writers.py'))], env=env).returncode)
