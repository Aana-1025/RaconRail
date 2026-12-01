"""Exercise the shared private writer gate against isolated app and database fixtures."""
import os
from pathlib import Path
import subprocess
import sys

env = os.environ.copy()
env['RR_LIFECYCLE_TESTS'] = '1'
sys.exit(subprocess.run([sys.executable, str(Path(__file__).with_name('verify_usage.py'))], env=env).returncode)
