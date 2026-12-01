"""Verify the fenced output cleanup boundary in a disposable PostgreSQL database."""
import os
from pathlib import Path
import subprocess
import sys

env = os.environ.copy()
env.update(RR_ACCESS_TESTS='1', RR_RUN_TESTS='1', RR_LIFECYCLE_TESTS='1')
sys.exit(subprocess.run([sys.executable, str(Path(__file__).with_name('verify_pg.py'))], env=env).returncode)
