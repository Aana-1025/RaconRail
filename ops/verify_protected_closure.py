"""Protected closure in disposable PostgreSQL, Keycloak, Chromium and a separate journal process."""
from contextlib import ExitStack, contextmanager
import os
from pathlib import Path
import secrets
import socket
import struct
import subprocess
import sys
import time
import uuid
import zipfile

import requests

from verify_findings import verify_chromium


@contextmanager
def child(argv, env, log):
    with log.open('w', encoding='utf-8') as output:
        process = subprocess.Popen(argv, env=env, stdout=output, stderr=subprocess.STDOUT)
        try:
            yield process
        finally:
            stop(process)


def stop(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=12)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=5)


def ready(process, probe):
    for _ in range(50):
        if process.poll() is not None:
            break
        try:
            if probe():
                return True
        except requests.RequestException:
            pass
        time.sleep(.3)
    return False


def verify_protected(root, env, appenv, temp, evidence, app, origin, issuer, java, staging,
                     browser_factory, login, owner, password, check):
    database = env['RR_TEST_DB_CONTAINER']
    ownership = subprocess.check_output(['docker','inspect',database,'--format',
        '{{ index .Config.Labels "dev.reconrail.test" }}'], text=True, timeout=10).strip()
    check('protected closure uses only the owned disposable PostgreSQL database', ownership == database)

    def sql(statement):
        result = subprocess.run(['docker','exec','-i',database,'psql','-X','-qAt','-v','ON_ERROR_STOP=1',
            '-U','postgres','-d','reconrail'], input=statement, text=True, capture_output=True, timeout=10)
        if result.returncode:
            raise RuntimeError('Assertion failed: protected fixture database operation')
        return result.stdout.strip()

    identity = owner.get(origin+'/api/session', timeout=5).json()
    account = uuid.UUID(identity['accountId'])
    workspace = uuid.UUID(identity['workspaceId'])
    token = owner.get(origin+'/api/csrf', timeout=5).json()['token']
    case = owner.post(origin+'/api/v1/cases', headers={'Origin':origin,'X-CSRF-TOKEN':token,
        'Command-Key':'protected_closure_case_001'}, json={
        'title':'Protected closure fixture','purposeContext':{'purpose':'Compare saved sandbox evidence'},
        'providerNamespace':{'provider':'stripe','accountId':'acct_demo','sandboxId':'sandbox_demo','livemode':False},
        'appNamespace':{'systemId':'demo_orders','environmentId':'sandbox'},
    }, timeout=10)
    check('protected closure has an owned case', case.status_code == 201)
    case_id = uuid.UUID(case.json()['id'])
    generation = int(case.json()['generation'])
    predecessor = uuid.UUID(sql("SELECT runtime_id FROM rr.runtime_incarnation WHERE state='READY'"))
    held, handle = uuid.uuid4(), uuid.uuid4()
    original = staging.resolve(strict=True)
    check('supervisor identifies the actual predecessor staging root', original.is_relative_to(temp.resolve()))
    original_identity = (original.stat().st_dev, original.stat().st_ino)
    check('supervisor receives a nonzero staging directory identity', original_identity[1] != 0)
    held_file = original / str(handle)
    held_file.write_bytes(b'synthetic interrupted staging bytes')
    alternate = temp / 'successor-stage'
    alternate.mkdir()
    unrelated = alternate / str(handle)
    unrelated.write_bytes(b'different file using the same handle')
    sql(f"""BEGIN;
        INSERT INTO rr.intake(workspace_id,case_id,intake_id,state,first_received_at,expires_at,temporary_handle,
            received_bytes,slot_held,receipt_account_generation,receipt_case_generation,staging_incarnation,staged_charge_bytes)
        VALUES ('{workspace}','{case_id}','{held}','RECEIVING',now(),now(),'{handle}',{held_file.stat().st_size},true,
            {int(identity['sessionGeneration'])},{generation},'{predecessor}',4096);
        UPDATE rr.service_admission SET staged_pairs=1,staged_bytes=4096 WHERE singleton=1 AND staged_pairs=0 AND staged_bytes=0;
        COMMIT;
        """)
    check('original pending intake is durably charged', sql('SELECT staged_pairs,staged_bytes FROM rr.service_admission') == '1|4096')
    stop(app)
    check('supervisor observed termination of the exact predecessor process', app.poll() is not None)
    sql(f"UPDATE rr.runtime_incarnation SET state='EXITED',row_version=row_version+1 WHERE runtime_id='{predecessor}' AND state='READY';")
    check('supervisor records the same predecessor as exited',
          sql(f"SELECT state FROM rr.runtime_incarnation WHERE runtime_id='{predecessor}'") == 'EXITED')
    check('supervisor distinguishes original storage from a same-name replacement',
          (original.stat().st_dev, original.stat().st_ino) == original_identity
          and (alternate.stat().st_dev, alternate.stat().st_ino) != original_identity
          and not held_file.is_symlink() and held_file.is_file() and unrelated.is_file())

    jar = root/'target/reconrail-0.1.0-SNAPSHOT.jar'
    with zipfile.ZipFile(jar) as artifact:
        check('protected proof adapter is absent from the distributed app',
              not any('ProtectedRecoveryFixture' in entry for entry in artifact.namelist()))
    launch = [java, '-Duser.timezone=UTC', f'-Dloader.path={root / "target/test-classes"}',
              '-Dloader.main=dev.reconrail.lifecycle.ProtectedRecoveryFixture', '-cp', str(jar),
              'org.springframework.boot.loader.launch.PropertiesLauncher']
    with socket.socket() as listener:
        listener.bind(('127.0.0.1',0))
        journal_port = listener.getsockname()[1]
    authority_home = temp/'authority-storage'
    authority_home.mkdir()
    key = secrets.token_hex(32)
    journal_env = {**env,'RR_FIXTURE_JOURNAL_PORT':str(journal_port),'RR_FIXTURE_KEY':key,
                   'RR_FIXTURE_AUTHORITY':str(authority_home/'head.rrj'),'RR_FIXTURE_MIRROR':str(temp/'app-mirror.rrj')}
    head_url = f'http://127.0.0.1:{journal_port}/head'
    def head():
        result = requests.get(head_url,headers={'X-Fixture-Key':key},timeout=2)
        result.raise_for_status()
        data = result.content
        if len(data) != 78 or struct.unpack('>H',data[:2])[0] != 36:
            raise RuntimeError('Assertion failed: independent journal head format')
        return struct.unpack('>q',data[38:46])[0],data[46:]

    target = {**appenv,'SPRING_PROFILES_ACTIVE':'auth,rr-protected-fixture','RR_RECOVERY_REQUIRED':'true',
              'RR_INTAKE_STAGING_ROOT':str(alternate),'RR_FIXTURE_JOURNAL_PORT':str(journal_port),
              'RR_FIXTURE_KEY':key,'RR_FIXTURE_MIRROR':journal_env['RR_FIXTURE_MIRROR'],
              'RR_FIXTURE_EXITED_RUNTIME':str(predecessor)}
    server = [*launch,'--server.address=127.0.0.1',f'--server.port={origin.rsplit(":",1)[1]}']
    with ExitStack() as resources:
        authority = resources.enter_context(child([*launch,'journal'],journal_env,evidence/'protected-journal.log'))
        check('independent journal process has its own durable empty head', ready(authority,lambda:head()[0] == 0))
        with child(server,{**target,'RR_FIXTURE_REMOVED_HANDLE':str(uuid.uuid4())},evidence/'unproven-staging-app.log') as blocked:
            failed = blocked.wait(timeout=30)
            reason = (evidence/'unproven-staging-app.log').read_text(encoding='utf-8')
            check('protected startup refuses unrelated staging proof', failed != 0 and 'RECOVERY_STAGING_REMOVAL_UNPROVEN' in reason)
        check('refused startup keeps the original staged bytes and charge', held_file.exists()
              and sql('SELECT staged_pairs,staged_bytes FROM rr.service_admission') == '1|4096')

        held_file.unlink()
        check('supervisor confirms removal on the original storage only', not held_file.exists()
              and unrelated.is_file() and (original.stat().st_dev, original.stat().st_ino) == original_identity)
        current = resources.enter_context(child(server,{**target,'RR_FIXTURE_REMOVED_HANDLE':str(handle)},evidence/'protected-app.log'))
        check('protected successor opens only after exact recovery', ready(current,lambda:
            requests.get(origin+'/api/session',timeout=2).status_code == 401))
        check('startup closes the interrupted receipt and releases the exact charge',
              sql(f"SELECT state,slot_held,staged_charge_bytes FROM rr.intake WHERE intake_id='{held}'") == 'LOST|f|0'
              and sql('SELECT staged_pairs,staged_bytes FROM rr.service_admission') == '0|0' and unrelated.exists())
        owner_live = browser_factory()
        response,_ = login(owner_live,'alice')
        check('protected owner signs in and sees exact case before closure', response.status_code in (302,303)
              and owner_live.get(origin+'/api/v1/cases/'+str(case_id),timeout=5).status_code == 200)
        neighbor_live = browser_factory()
        login(neighbor_live,'bob')
        verify_chromium(root,env,evidence,'protected-closure-browser.json',{
            'origin':origin,'profile':str(temp/'protected-browser-profile'),
            'cookie':next(cookie.value for cookie in owner_live.cookies if cookie.name=='rr_dev_session'),
            'protectedClosure':{'issuer':issuer,'user':'alice','password':password},
        },check)
        check('closure revokes the old session while keeping the neighboring owner active',
              owner_live.get(origin+'/api/session',timeout=5).status_code == 401
              and neighbor_live.get(origin+'/api/session',timeout=5).status_code == 200)
        acknowledged = head()
        check('independent journal has exactly one durable matching account closure', acknowledged[0] == 1 and
            sql(f"SELECT count(*) FROM rr.deletion_operation WHERE account_id='{account}' AND scope_kind='ACCOUNT' "
                "AND fenced_commit_known AND journal_sequence=1 AND octet_length(receipt_sha256)=32") == '1')
        for _ in range(45):
            if sql(f"SELECT state FROM rr.account WHERE account_id='{account}'") == 'CLOSED':
                break
            time.sleep(.4)
        check('scheduled cleanup removes the account workspace and case',
              sql(f"SELECT state FROM rr.account WHERE account_id='{account}'") == 'CLOSED'
              and sql(f"SELECT count(*) FROM rr.workspace WHERE workspace_id='{workspace}'") == '0')
        stop(authority)
        reopened = resources.enter_context(child([*launch,'journal'],journal_env,evidence/'reopened-journal.log'))
        check('journal process restart preserves the authoritative head independently of PostgreSQL',
              ready(reopened,lambda:head() == acknowledged))


if __name__ == '__main__':
    environment = {**os.environ, **dict.fromkeys((
        'RR_ACCESS_TESTS','RR_OIDC_TESTS','RR_SECURITY_ONLY','RR_INTAKE_TESTS','RR_INTAKE_FLOW','RR_PROTECTED_CLOSURE',
    ), '1')}
    sys.exit(subprocess.run([sys.executable,str(Path(__file__).with_name('verify_pg.py'))],env=environment).returncode)
