"""Verify published findings at real PostgreSQL, HTTP and Chromium boundaries."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import time

PROVIDER_AMOUNT = '900719925474099312345'
EXPECTED_AMOUNT = '900719925474099312346'


def financial_fixture(root, envelope):
    examples = root / 'docs/04-apis-integrations/examples'
    provider = json.loads((examples / 'provider.json').read_text())['records']
    application = json.loads((examples / 'application.json').read_text())['records']
    provider[0].update(id='pi_http', latestChargeId='ch_http', amount=PROVIDER_AMOUNT,
                       amountReceived=PROVIDER_AMOUNT)
    provider[1].update(id='ch_http', paymentIntentId='pi_http', amount=PROVIDER_AMOUNT,
                       amountCaptured=PROVIDER_AMOUNT)
    application[0].update(id='order_http', paymentReference='pi_http', expectedAmount=EXPECTED_AMOUNT)
    return (envelope('provider','2025-09-30.clover',provider),
            envelope('application','rr-app-export-v1',application), PROVIDER_AMOUNT)


def verify_findings(root, env, temp, evidence, origin, case_id, run_id, input_id, owner, neighbor, check, run_status,
                    review, run_body, run_headers, canonical, login, browser_session):
    case_path=f'/api/v1/cases/{case_id}'
    path=f'{case_path}/runs/{run_id}/findings'
    def page(params=None):
        return owner.get(origin+path, params=params, timeout=5)

    # Independent fixture oracle: 600 s elapsed exceeds 60 s grace, USD equals USD,
    # and the two exact integers differ by one minor unit.
    oracle={'DOM-F-001':'DISCREPANCY','DOM-F-002':'CONSISTENT','DOM-F-003':'DISCREPANCY'}
    all_items=page()
    check('published items match the independent state, currency and amount oracle',
          all_items.status_code==200 and {f['ruleId']:f['classification'] for f in all_items.json()['items']}==oracle
          and len(all_items.json()['items'])==3 and 'no-store' in all_items.headers.get('Cache-Control',''))
    summary=run_status['summary']['checks']
    check('frozen summary retains independent eligible counts',
          summary['state']['discrepancy']=='1' and summary['currency']['consistent']=='1'
          and summary['amount']['discrepancy']=='1' and all(c['eligible']=='1' for c in summary.values()))
    first=page({'pageSize':'1'}).json()
    second=page({'pageSize':'1','cursor':first['nextCursor']}).json()
    third=page({'pageSize':'1','cursor':second['nextCursor']}).json()
    items=all_items.json()['items']
    check('classification and UUID keyset returns each finding once',
          [*first['items'],*second['items'],*third['items']]==items and 'nextCursor' not in third
          and [(f['classification'],f['id']) for f in items]==sorted((f['classification'],f['id']) for f in items))
    for params in ({'pageSize':'2','cursor':first['nextCursor']},
                   {'pageSize':'1','cursor':first['nextCursor'],'classification':'CONSISTENT'},
                   {'pageSize':'1','cursor':('A' if first['nextCursor'][0]!='A' else 'B')+first['nextCursor'][1:]}):
        response=page(params)
        check('cursor rejects changed scope or invalid signature',response.status_code==400
              and response.json()['code']=='invalid_cursor')
    for params in ({'pageSize':'51'}, {'classification':'CLEAN'}, {'sort':'id'}, [('ruleId','DOM-F-001'),('ruleId','DOM-F-002')]):
        check('unsupported finding query is rejected',page(params).status_code==400)
    filtered=page({'ruleId':'DOM-F-003','classification':'DISCREPANCY','subjectKind':'ORDER'})
    check('approved filters intersect without returning detail payload',filtered.status_code==200
          and len(filtered.json()['items'])==1 and all(k not in filtered.json()['items'][0]
          for k in ('sourceRefs','sourceRecords','observedValues')))
    amount=filtered.json()['items'][0]
    detail=owner.get(origin+path+'/'+amount['id'],timeout=5)
    body=detail.json()
    check('finding detail preserves exact amounts and accepted source membership',detail.status_code==200
          and body['observedValues']['providerAmount']==PROVIDER_AMOUNT
          and body['observedValues']['expectedAmount']==EXPECTED_AMOUNT
          and body['ruleContext']['inputVersionId']==input_id
          and {r['record']['id'] for r in body['sourceRecords']}=={'pi_http','ch_http','order_http'}
          and {'artifactRole':'application','recordIndex':0,'fieldPointer':'/expectedAmount'} in body['sourceRefs'])
    temporal=next(item for item in items if item['ruleId']=='DOM-F-001')
    timed=owner.get(origin+path+'/'+temporal['id'],timeout=5).json()
    check('state finding retains independent observation and bound',timed['observedValues']['elapsedLowerBoundUs']=='600000000'
          and timed['observedValues']['graceUs']=='60000000'
          and all(r['record']['observation']['clockErrorUs']=='0' for r in timed['sourceRecords']))
    foreign=neighbor.get(origin+path+'/'+amount['id'],timeout=5)
    foreign_cursor=neighbor.get(origin+path,params={'cursor':'invalid'},timeout=5)
    check('foreign principal is denied before cursor validation',foreign.status_code==404
          and foreign.json()['code']=='not_found' and foreign_cursor.status_code==404)

    def qualified_run(declaration, expected):
        config={**review['config'],'flowDeclarations':{**review['config']['flowDeclarations'],'oneTime':declaration}}
        other_review={**review,'config':config}
        digest=hashlib.sha256(canonical('rr.review.v1','Review',other_review)).hexdigest()
        command={**run_body,'config':config,'reviewDigest':digest}
        response=owner.post(origin+case_path+'/runs',json=command,
                            headers={**run_headers,'Command-Key':'rr13_qualification_'+expected.lower()},timeout=8)
        check('qualification run admitted',response.status_code==202)
        alternate=origin+case_path+'/runs/'+response.json()['id']
        for _ in range(100):
            status=owner.get(alternate,timeout=5).json()['state']
            if status not in ('QUEUED','RUNNING','RETRY_WAIT'): break
            time.sleep(.1)
        results=owner.get(alternate+'/findings',timeout=5)
        check('qualification outcome remains visible in all three checks',status=='PUBLISHED'
              and results.status_code==200 and len(results.json()['items'])==3
              and {f['classification'] for f in results.json()['items']}=={expected})
        wrong=owner.get(alternate+'/findings',params={'pageSize':'1','cursor':first['nextCursor']},timeout=5)
        check('cursor cannot be reused in another owned run',wrong.status_code==400 and wrong.json()['code']=='invalid_cursor')
        return alternate.removeprefix(origin).removeprefix('/api/v1')+'/findings'

    unsupported=qualified_run(False,'UNSUPPORTED')
    uncertain=qualified_run(None,'MORE_EVIDENCE_NEEDED')
    with browser_session() as ui_session:
        signed_in,_=login(ui_session,'alice')
        check('browser fixture has its own authenticated session',signed_in.status_code in (302,303))
        cookie=next(c for c in ui_session.cookies if c.name=='rr_dev_session')
        ui_path=path.removeprefix('/api/v1')
        payload={'origin':origin,'path':ui_path,'amountId':amount['id'],'stateId':temporal['id'],
                 'expectedAmount':EXPECTED_AMOUNT,'inputId':input_id,'unsupported':unsupported,'uncertain':uncertain,
                 'cookie':cookie.value,'profile':str(temp/'rr13-browser-profile')}
        verify_chromium(root,env,evidence,'findings-browser.json',payload,check)


def verify_chromium(root, env, evidence, filename, payload, check):
    report=evidence/filename
    try:
        result=subprocess.run([env['RR_NODE'],str(root/'ops/verify_findings_browser.mjs')],
                              input=json.dumps(payload),text=True,capture_output=True,timeout=90)
    except (OSError, subprocess.TimeoutExpired) as error:
        report.write_text(json.dumps(
            {'status':'FAIL','error':type(error).__name__,'winerror':getattr(error,'winerror',None)}))
        raise RuntimeError('Chromium verifier could not complete its process') from None
    if result.returncode:
        failure=next((line for line in result.stderr.splitlines() if line.startswith('Browser assertion failed while ')),
                     'Browser process returned a nonzero exit')
        completed=json.loads(result.stdout) if result.stdout.strip() else []
        report.write_text(json.dumps({'status':'FAIL','reason':failure,'checks':completed}))
        raise RuntimeError(failure)
    checks=json.loads(result.stdout)
    report.write_text(json.dumps({'status':'PASS','checks':checks}))
    for name in checks:
        check(name,True)


if __name__=='__main__':
    env=os.environ.copy()
    env.update(dict.fromkeys(('RR_ACCESS_TESTS','RR_OIDC_TESTS','RR_SECURITY_ONLY','RR_CASE_TESTS','RR_INTAKE_TESTS',
                             'RR_CASE_FLOW','RR_INTAKE_FLOW','RR_INPUT_FLOW','RR_RUN_TESTS','RR_RUN_FLOW',
                             'RR_OUTPUT_FLOW','RR_FINDINGS_FLOW'),'1'))
    sys.exit(subprocess.run([sys.executable,str(Path(__file__).with_name('verify_pg.py'))],env=env).returncode)
