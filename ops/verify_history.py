"""Exercise frozen input/run history and comparison with disposable synthetic evidence."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import time
from uuid import UUID

from verify_findings import PROVIDER_AMOUNT, verify_chromium


def verify_history(root,env,temp,evidence,origin,case_id,first_run,first_input,owner,neighbor,
                   check,original,headers,canonical,upload,provider,application,login,browser_session):
    case_id=str(UUID(case_id))
    base=f'{origin}/api/v1/cases/{case_id}'
    second_provider=json.loads(provider)
    second_application=json.loads(application)
    for artifact in (second_provider,second_application):
        artifact.update(captureId='00000000-0000-4000-8000-000000001414',coverage='selected',
                        capturedAt='2026-11-22T05:00:00Z')
    second_application['records'][0]['expectedAmount']=PROVIDER_AMOUNT
    accepted=upload('rr14_second_evidence_01',json.dumps(second_provider).encode(),json.dumps(second_application).encode())
    check('second paired upload admitted',accepted.status_code==202)

    def wait_for(url,key,pending):
        for _ in range(120):
            response=owner.get(url,timeout=5)
            if response.status_code!=200:
                raise RuntimeError('History fixture polling response failed')
            value=response.json()
            if value[key] not in pending: return value
            time.sleep(.1)
        raise RuntimeError('History fixture exceeded its polling bound')

    receipt=wait_for(base+'/intakes/'+accepted.json()['id'],'state',('RECEIVING','VALIDATION_PENDING','VALIDATING','VALIDATED'))
    check('a second complete pair creates a distinct immutable input',receipt['state']=='ACCEPTED'
          and receipt['inputVersionId']!=first_input['id'])
    second_id=receipt['inputVersionId']
    descriptor=owner.get(base+'/inputs/'+second_id,timeout=5).json()
    newest=owner.get(base+'/inputs',params={'pageSize':1},timeout=5).json()
    older=owner.get(base+'/inputs',params={'pageSize':1,'cursor':newest['nextCursor']},timeout=5).json()
    check('input cursor enumerates the two original descriptors',
          newest['items']==[descriptor] and older['items']==[first_input]
          and 'nextCursor' not in older and descriptor['digests']!=first_input['digests']
          and descriptor['captureContext']['providerCoverage']=='selected')

    def start(config,key):
        intent={'inputVersionId':second_id,'inputDigests':descriptor['digests'],
                **original['versions'],'config':config,'referenceAt':'2026-01-01T10:12:00Z'}
        review={**intent,'namespaces':descriptor['namespaces'],'captureContext':descriptor['captureContext']}
        digest=hashlib.sha256(canonical('rr.review.v1','Review',review)).hexdigest()
        response=owner.post(base+'/runs',json={**intent,'reviewDigest':digest},
                            headers={**headers,'Command-Key':key},timeout=10)
        check('explicit frozen history run admitted',response.status_code==202)
        return response.json()['id']

    config={**original['frozenConfig'],'graceUs':'120000000'}
    second_run=start(config,'rr14_second_run_01')
    second=wait_for(base+'/runs/'+second_run,'state',('QUEUED','RUNNING','RETRY_WAIT'))
    check('new published run records exact changed reference and config',
          second['state']=='PUBLISHED' and second['frozenConfig']==config
          and second['referenceAt']=='2026-01-01T10:12:00Z' and second['configDigest']!=original['configDigest']
          and second['inputVersionId']==second_id and second['summary']['checks']['amount']['consistent']=='1')

    # A fixture-scoped publication failure exercises the real worker rollback and failure state.
    container=env['RR_TEST_DB_CONTAINER']
    if not container.startswith('rr-pg-'):
        raise RuntimeError('History fault requires the owned disposable database')
    label=subprocess.check_output(['docker','inspect','--format','{{index .Config.Labels "dev.reconrail.test"}}',container],
                                  text=True,timeout=15).strip()
    if label!=container:
        raise RuntimeError('Unexpected history fault database ownership')

    def sql(statement):
        subprocess.run(['docker','exec','-i',container,'psql','-X','-q','-v','ON_ERROR_STOP=1','-U','postgres','-d','reconrail'],
                       input=statement,text=True,capture_output=True,check=True,timeout=20)
    sql(f"""
        CREATE FUNCTION rr.history_fixture_failure() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
          IF NEW.case_id='{case_id}' AND EXISTS (
            SELECT 1 FROM rr.analysis_run r WHERE r.workspace_id=NEW.workspace_id
              AND r.case_id=NEW.case_id AND r.run_id=NEW.run_id AND r.config->>'graceUs'='120000001'
          ) THEN RAISE EXCEPTION 'synthetic RR-14 publication failure'; END IF;
          RETURN NEW;
        END $$;
        CREATE TRIGGER history_fixture_failure BEFORE INSERT ON rr.finding
          FOR EACH ROW EXECUTE FUNCTION rr.history_fixture_failure();
    """)
    try:
        failed_id=start({**config,'graceUs':'120000001'},'rr14_failed_run_01')
        failed=wait_for(base+'/runs/'+failed_id,'state',('QUEUED','RUNNING','RETRY_WAIT'))
        check('later real worker failure remains visible without a published summary',
              failed['state']=='FAILED' and failed['attemptCount']==1 and 'summary' not in failed)
    finally:
        sql('DROP TRIGGER history_fixture_failure ON rr.finding; DROP FUNCTION rr.history_fixture_failure();')

    recent=owner.get(base+'/runs',params={'pageSize':1},timeout=5).json()
    previous=owner.get(base+'/runs',params={'pageSize':1,'cursor':recent['nextCursor']},timeout=5).json()
    check('run history cursor preserves the failed run and prior published run in order',
          recent['items'][0]['id']==failed_id and previous['items'][0]['id']==second_run)
    check('later runs leave the earlier input and result unchanged',
          owner.get(base+'/runs/'+first_run,timeout=5).json()==original
          and owner.get(base+'/inputs/'+first_input['id'],timeout=5).json()==first_input)
    check('foreign session cannot read either pair member',
          all(neighbor.get(base+'/runs/'+item,timeout=5).status_code==404 for item in [first_run,second_run]))

    with browser_session() as session:
        signed_in,_=login(session,'alice')
        check('history Chromium fixture has an authenticated owned session',signed_in.status_code in (302,303))
        cookie=next(c for c in session.cookies if c.name=='rr_dev_session')
        payload={'origin':origin,'cookie':cookie.value,'profile':str(temp/'rr14-browser-profile'),
                 'history':{'casePath':f'/cases/{case_id}','left':first_run,'right':second_run,
                            'failed':failed_id,'firstInput':first_input['id'],'secondInput':second_id,
                            'oldDigest':original['configDigest'],'oldReference':original['referenceAt']}}
        verify_chromium(root,env,evidence,'history-browser.json',payload,check)


if __name__=='__main__':
    env=os.environ.copy()
    env.update(dict.fromkeys(('RR_ACCESS_TESTS','RR_OIDC_TESTS','RR_SECURITY_ONLY','RR_CASE_TESTS','RR_INTAKE_TESTS',
                             'RR_CASE_FLOW','RR_INTAKE_FLOW','RR_INPUT_FLOW','RR_RUN_TESTS','RR_RUN_FLOW',
                             'RR_OUTPUT_FLOW','RR_FINDINGS_FLOW','RR_HISTORY_FLOW'),'1'))
    sys.exit(subprocess.run([sys.executable,str(Path(__file__).with_name('verify_pg.py'))],env=env).returncode)
