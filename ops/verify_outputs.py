"""Run the RR-12 private-batch and atomic-publication boundaries."""
import os,subprocess,sys
from pathlib import Path
def main():
    env=os.environ.copy();env.update(RR_ACCESS_TESTS='1',RR_OIDC_TESTS='1',RR_SECURITY_ONLY='1',RR_CASE_TESTS='1',RR_INTAKE_TESTS='1',RR_CASE_FLOW='1',RR_INTAKE_FLOW='1',RR_INPUT_FLOW='1',RR_RUN_TESTS='1',RR_RUN_FLOW='1',RR_OUTPUT_FLOW='1')
    return subprocess.run([sys.executable,str(Path(__file__).with_name('verify_pg.py'))],env=env).returncode
if __name__=='__main__':sys.exit(main())
