"""Real local Keycloak authorization-code browser protocol checks; synthetic identities only."""
import html,json,os,re,secrets,socket,subprocess,time,tempfile,struct,uuid,hashlib
from datetime import datetime,timezone
import http.cookiejar
from pathlib import Path
from urllib.parse import urlsplit,urlunsplit,parse_qsl,urlencode
import requests
IMAGE='quay.io/keycloak/keycloak@sha256:c68e286cacd87b942ac1939a0a1481461109d6acd3a57dc496969a319a76bbf0'
RUN_LAYOUTS={
 'Digests':[('provider','hexbytes',1,0),('application','hexbytes',1,0)],
 'ProviderNamespace':[('provider','text',1,0),('accountId','text',1,0),('sandboxId','text',1,0),('livemode','boolean',1,0)],
 'AppNamespace':[('systemId','text',1,0),('environmentId','text',1,0)],
 'Namespaces':[('provider','object:ProviderNamespace',1,0),('application','object:AppNamespace',1,0)],
 'CaptureContext':[(n,'uuid' if n=='captureId' else ('timestamp' if n.endswith('At') else 'text'),1,0) for n in ['captureId','providerCapturedAt','applicationCapturedAt','providerCoverage','applicationCoverage','providerSourceVersion','applicationSourceVersion','providerExporterVersion','applicationExporterVersion']],
 'FlowDeclarations':[(n,'boolean',1,1) for n in ['oneTime','fullOriginal','automaticCapture','noAdjustments','noSubscription','noConnect','noSplit']],
 'RunConfig':[('graceUs','integer',0,1),('freshnessLimitUs','integer',0,1),('flowDeclarations','object:FlowDeclarations',1,0)],
 'Review':[('inputVersionId','uuid',1,0),('inputDigests','object:Digests',1,0),('normalizerVersion','text',1,0),('namespaces','object:Namespaces',1,0),('captureContext','object:CaptureContext',1,0),('rulesVersion','text',1,0),('currencyVersion','text',1,0),('config','object:RunConfig',1,0),('referenceAt','timestamp',0,0)]}
def run_canonical(domain,layout,value):
    def sized(raw):return struct.pack('>I',len(raw))+raw
    def obj(name,item):
        fields=RUN_LAYOUTS[name];out=struct.pack('>I',len(fields))
        for field,kind,required,nullable in fields:
            if field not in item:
                if required:raise ValueError('missing canonical field')
                out+=b'\0'
            elif item[field] is None:
                if not nullable:raise ValueError('non-null canonical field')
                out+=b'\1'
            else:out+=b'\2'+typed(kind,item[field])
        return out
    def typed(kind,item):
        if kind.startswith('object:'):return b'\x08'+obj(kind[7:],item)
        if kind=='text':return b'\x01'+sized(item.encode())
        if kind=='integer':return b'\x02'+sized(item.encode('ascii'))
        if kind=='boolean':return b'\x05'+(b'\1' if item else b'\0')
        if kind=='uuid':return b'\x03'+uuid.UUID(item).bytes
        if kind=='hexbytes':return b'\x06'+sized(bytes.fromhex(item))
        if kind=='timestamp':
            parsed=datetime.fromisoformat(item.replace('Z','+00:00')).astimezone(timezone.utc);micros=int(parsed.timestamp())*1_000_000+parsed.microsecond
            return b'\x04'+struct.pack('>q',micros)
        raise ValueError(kind)
    return domain.encode('ascii')+b'\0'+struct.pack('>I',1)+obj(layout,value)
def verify(root,env,evidence,*,runtime=None,extra_users=()):
    stage='setup';container=None;app=None;checks=[]
    def port():
        with socket.socket() as s:s.bind(('127.0.0.1',0));return s.getsockname()[1]
    def run(args):
        p=subprocess.run(args,capture_output=True,text=True,timeout=120)
        if p.returncode:raise RuntimeError('Owned integration resource operation failed')
        return p.stdout.strip()
    kcport,appport=runtime.ports if runtime else (port(),port())
    origin=f'http://127.0.0.1:{appport}';issuer=f'http://127.0.0.1:{kcport}/realms/reconrail'
    fixture_root=runtime.fixture_root if runtime else root/'tmp'
    class LoopbackCookiePolicy(http.cookiejar.DefaultCookiePolicy):
        def return_ok_secure(self,cookie,request):
            uri=urlsplit(request.get_full_url())
            if uri.scheme=='http' and uri.hostname=='127.0.0.1' and uri.port==kcport:return True
            return super().return_ok_secure(cookie,request)
    class BrowserSession(requests.Session):
        # Match the real Chromium loopback-cookie behavior observed in browser tests.
        # Server flags stay intact; this applies only to this owned local IdP port.
        def prepare_request(self,request):
            prepared=super().prepare_request(request)
            prepared._cookies.set_policy(LoopbackCookiePolicy())
            prepared.headers.pop('Cookie',None)
            prepared.prepare_cookies(prepared._cookies)
            return prepared
    try:
        if not fixture_root.resolve().is_relative_to(root.resolve()):raise RuntimeError('Unsafe temporary root')
        with tempfile.TemporaryDirectory(prefix='rr-oidc-',dir=fixture_root) as directory:
            temp=Path(directory);client_secret=secrets.token_urlsafe(32);passwords={u:secrets.token_urlsafe(20) for u in ('alice','bob',*extra_users)}
            realm={'realm':'reconrail','enabled':True,'duplicateEmailsAllowed':True,'registrationAllowed':False,'resetPasswordAllowed':False,'clients':[{'clientId':'reconrail-local','enabled':True,'publicClient':False,'secret':client_secret,'standardFlowEnabled':True,'directAccessGrantsEnabled':False,'redirectUris':[origin+'/login/oauth2/code/reconrail'],'webOrigins':[origin],'attributes':{'pkce.code.challenge.method':'S256'}}],'users':[{'username':u,'firstName':'Local','lastName':'Fixture','enabled':True,'email':'same-synthetic@example.invalid','emailVerified':True,'credentials':[{'type':'password','value':passwords[u],'temporary':False}]} for u in passwords]}
            realmfile=temp/'realm.json';realmfile.write_text(json.dumps(realm),encoding='utf-8')
            idp_network,idp_port=runtime.idp_network() if runtime else (['--publish',f'127.0.0.1:{kcport}:8080'],[])
            container=run(['docker','run','--detach','--rm','--name','rr-idp-'+secrets.token_hex(5),'--label','dev.reconrail.test=oidc','--memory','1g','--cpus','2',*idp_network,'--mount',f'type=bind,source={realmfile},target=/opt/keycloak/data/import/realm.json,readonly',IMAGE,'start-dev','--import-realm',f'--hostname=http://127.0.0.1:{kcport}','--http-enabled=true',*idp_port])
            # Cold Keycloak augmentation plus its first schema creation can exceed
            # 90 seconds on a resource-constrained shared Docker Desktop host.
            for n in range(180):
                try:
                    r=requests.get(issuer+'/.well-known/openid-configuration',timeout=2)
                    if r.status_code==200:break
                except requests.RequestException:pass
                if n%5==4:
                    state=subprocess.run(['docker','inspect',container,'--format','{{.State.Running}}'],capture_output=True,text=True,timeout=15)
                    if state.returncode or state.stdout.strip()!='true':raise RuntimeError('IdP container exited before readiness')
                time.sleep(1)
            else:raise RuntimeError('IdP readiness failed')
            checks.append({'name':'real local Keycloak discovery ready','status':'PASS'})
            appenv=env.copy();appenv.update(SPRING_PROFILES_ACTIVE='auth',RR_AUTH_DEVELOPMENT='true',RR_AUTH_ORIGIN=origin,RR_AUTH_ISSUER=issuer,RR_AUTH_CLIENT_ID='reconrail-local',RR_AUTH_CLIENT_SECRET=client_secret,RR_AUTH_JDBC_URL=env['RR_TEST_JDBC_URL'],RR_AUTH_JDBC_USER=env['RR_TEST_JDBC_USER'],RR_AUTH_JDBC_PASSWORD=env['RR_TEST_JDBC_PASSWORD'])
            if os.environ.get('RR_INTAKE_FLOW')=='1':
                staging=temp/'intake-staging';staging.mkdir()
                appenv.update(RR_WORKER_JDBC_URL=env['RR_TEST_JDBC_URL'],RR_WORKER_JDBC_USER=env['RR_TEST_WORKER_USER'],RR_WORKER_JDBC_PASSWORD=env['RR_TEST_WORKER_PASSWORD'],RR_MAINTENANCE_JDBC_URL=env['RR_TEST_JDBC_URL'],RR_MAINTENANCE_JDBC_USER=env['RR_TEST_MAINTENANCE_USER'],RR_MAINTENANCE_JDBC_PASSWORD=env['RR_TEST_MAINTENANCE_PASSWORD'],RR_INTAKE_STAGING_ROOT=str(staging),RR_INTAKE_FREE_SPACE_FLOOR_BYTES='0')
            # Boot relaxed names map these environment variables to rr.auth.* properties.
            java=str(Path(env['JAVA_HOME'])/'bin'/('java.exe' if os.name=='nt' else 'java'))
            def start_application(logname):
                output=(evidence/logname).open('w',encoding='utf-8')
                try:
                    if runtime:
                        process=runtime.start_application(appenv,output)
                    else:
                        process=subprocess.Popen([java,'-Duser.timezone=UTC','-jar',str(root/'target/reconrail-0.1.0-SNAPSHOT.jar'),f'--server.port={appport}'],env=appenv,stdout=output,stderr=subprocess.STDOUT)
                except Exception:
                    output.close()
                    raise
                for n in range(60):
                    try:
                        ready=requests.get(origin+'/api/session',timeout=2)
                        if ready.status_code==401:return process,output
                    except requests.RequestException:pass
                    if process.poll() is not None:raise RuntimeError('Auth application startup failed')
                    time.sleep(1)
                raise RuntimeError('Auth application readiness failed')
            if os.environ.get('RR_REPLAY_TESTS')=='1':
                stage='required-recovery-startup'
                with (evidence/'required-recovery-app.log').open('w',encoding='utf-8') as output:
                    locked=subprocess.run([java,'-Duser.timezone=UTC','-jar',str(root/'target/reconrail-0.1.0-SNAPSHOT.jar'),
                        f'--server.port={appport}'],env={**appenv,'RR_RECOVERY_REQUIRED':'true'},
                        stdout=output,stderr=subprocess.STDOUT,timeout=45)
                if locked.returncode==0 or 'RECOVERY_PROOF_ADAPTER_REQUIRED' not in (evidence/'required-recovery-app.log').read_text(encoding='utf-8'):
                    raise RuntimeError('Assertion failed: protected startup requires independent recovery adapters')
                checks.append({'name':'protected startup fails closed without independent recovery adapters','status':'PASS'})
            app,logfile=start_application('oidc-app.log')
            if os.environ.get('RR_BROWSER_HOLD')=='1':
                control=root/'.local-tools/research/rr06/browser-control.json';release=root/'.local-tools/research/rr06/browser-release'
                if release.exists():release.unlink()
                control.write_text(json.dumps({'origin':origin,'realm_file':str(realmfile),'release':str(release)}))
                print('READY FOR LOCAL BROWSER CHECK '+origin,flush=True)
                for attempt in range(1800):
                    if release.exists():break
                    time.sleep(1)
                else:raise RuntimeError('Browser verification handoff timed out')
            def check(name,condition):
                if not condition:raise RuntimeError('Assertion failed: '+name)
                checks.append({'name':name,'status':'PASS'});print('PASS '+name,flush=True)
            def redirects(response,path):
                return response.headers.get('Location') in (path,origin+path)
            def login(browser,user,mutation=None,location=None,expected='/cases'):
                if location is None:
                    r=browser.get(origin+'/oauth2/authorization/reconrail',allow_redirects=False,timeout=5);assert r.status_code in [302,303]
                    location=r.headers['Location']
                parts=urlsplit(location);query=dict(parse_qsl(parts.query));check('S256 PKCE and state/nonce requested',query.get('code_challenge_method')=='S256' and bool(query.get('state')) and bool(query.get('nonce')) and query.get('scope')=='openid')
                if mutation=='nonce':query['nonce']='wrong-nonce'
                if mutation=='pkce':query['code_challenge']='A'*43
                if mutation:location=urlunsplit((parts.scheme,parts.netloc,parts.path,urlencode(query),parts.fragment))
                if mutation=='state':
                    bad=browser.get(origin+'/login/oauth2/code/reconrail',params={'code':'invalid','state':'wrong-state'},allow_redirects=False,timeout=5);check('wrong state has bounded failure',bad.status_code in [302,401,403])
                form=browser.get(location,timeout=10);match=re.search(r'<form\b(?=[^>]*\bid="kc-form-login")[^>]*\baction="([^"]+)"',form.text)
                if not match:raise RuntimeError('Missing callback; sign-in form IDs '+str(re.findall(r'<form[^>]*id="([^"]+)"',form.text)))
                response=browser.post(html.unescape(match.group(1)),data={'username':user,'password':passwords[user],'credentialId':''},allow_redirects=False,timeout=10)
                callback=response.headers.get('Location','')
                if not callback.startswith(origin+'/login/oauth2/code/reconrail?'):raise RuntimeError('Missing callback; submit status '+str(response.status_code)+'; profile action '+str('required-action' in response.text)+'; invalid credential '+str('Invalid username or password' in response.text)+'; cookie error '+str('Cookie not found' in response.text)+'; invalid request '+str('Invalid' in response.text))
                response=browser.get(callback,allow_redirects=False,timeout=15)
                if not redirects(response,expected):
                    (evidence/'callback-result.json').write_text(json.dumps({'status':response.status_code,'redirect_path':urlsplit(response.headers.get('Location','')).path,'body_title':re.search(r'<title>([^<]{0,80})</title>',response.text).group(1) if re.search(r'<title>([^<]{0,80})</title>',response.text) else None}))
                return response,callback
            availability=requests.get(origin+'/api/auth/availability',timeout=5)
            check('auth availability is public and explicitly enabled',availability.status_code==200 and availability.json()=={'enabled':True})
            check('unexpected Host is rejected',requests.get(origin+'/api/auth/availability',headers={'Host':'foreign.invalid'},timeout=5).status_code==400)
            browser=BrowserSession();stage='success-login';response,callback=login(browser,'alice','state');check('valid code signs in through real IdP',response.status_code in [302,303] and redirects(response,'/cases'))
            who=browser.get(origin+'/api/session',timeout=5);check('token-free internal session JSON',who.status_code==200 and set(who.json())=={'accountId','workspaceId','sessionGeneration','expiresAt','capabilities'});alice=who.json()
            check('private responses forbid caching and referrers','no-store' in who.headers.get('Cache-Control','') and who.headers.get('Referrer-Policy')=='no-referrer')
            check('session cookie flags',any(c.name=='rr_dev_session' for c in browser.cookies))
            stage='replay';replay=browser.get(callback,allow_redirects=False,timeout=10);check('used authorization code/state cannot sign in again',redirects(replay,'/sign-in?error=login'))
            stage='second-subject';other=BrowserSession();r,_=login(other,'bob');bob=other.get(origin+'/api/session',timeout=5);check('two subjects with same email stay isolated',bob.status_code==200 and bob.json()['accountId']!=alice['accountId'])
            if os.environ.get('RR_PROTECTED_CLOSURE') == '1':
                stage = 'protected-closure'
                from verify_protected_closure import verify_protected
                verify_protected(root,env,appenv,temp,evidence,app,origin,issuer,java,staging,
                                 BrowserSession,login,browser,passwords['alice'],check)
                return
            if os.environ.get('RR_REPLAY_TESTS')=='1':
                stage='closure-reauthentication'
                closing=BrowserSession();login(closing,'alice')
                csrf_token=closing.get(origin+'/api/csrf',timeout=5).json()['token']
                closure_headers={'Origin':origin,'X-CSRF-TOKEN':csrf_token,'Command-Key':'closure_sign_in_probe_001'}
                close_url=origin+'/api/v1/account/closures'
                close_body={'confirm':True,'expectedGeneration':alice['sessionGeneration'],'closureConfirmation':'A'*43}
                check('ordinary sign-in cannot authorize account closure',
                      closing.post(close_url,json=close_body,headers=closure_headers,timeout=5).status_code==403)
                challenge=closing.post(origin+'/api/v1/account/closure-reauthentication',json={'confirm':True},
                                       headers=closure_headers,allow_redirects=False,timeout=5)
                location=challenge.headers.get('Location','')
                parameters=dict(parse_qsl(urlsplit(location).query))
                check('dedicated closure login requests fresh OIDC authentication', challenge.status_code==303
                      and parameters.get('max_age')=='0' and parameters.get('prompt')=='login')
                continued=closing.get(origin+'/auth/closure-continue',allow_redirects=False,timeout=5)
                check('closure continuation uses the same pending OIDC request', continued.status_code==303
                      and continued.headers.get('Location')==location)
                callback_response,_=login(closing,'alice',location=location,expected='/account')
                check('fresh same-subject closure login returns to the account', redirects(callback_response,'/account'))
                current=closing.get(origin+'/api/session',timeout=5)
                confirmation=current.json().get('closureConfirmation','')
                check('fresh closure confirmation is session-bound and noncacheable', current.status_code==200
                      and re.fullmatch('[A-Za-z0-9_-]{43}',confirmation) and 'no-store' in current.headers.get('Cache-Control','')
                      and 'closureConfirmation' not in browser.get(origin+'/api/session',timeout=5).json())
                closure_headers.update({'X-CSRF-TOKEN':closing.get(origin+'/api/csrf',timeout=5).json()['token'],
                                        'Command-Key':'closure_submit_probe_001'})
                denied=closing.post(close_url,json={**close_body,'closureConfirmation':confirmation},headers=closure_headers,timeout=5)
                check('confirmed closure fails closed without the journal adapter', denied.status_code==503
                      and denied.json().get('code')=='dependency_unavailable' and closing.get(origin+'/api/session',timeout=5).status_code==200)
                status_url=origin+'/api/v1/closure-status'
                bad_receipt=requests.post(status_url,json={'receipt':'invalid'},headers={'Origin':origin},timeout=5)
                unknown_receipt=requests.post(status_url,json={'receipt':'A'*43},headers={'Origin':origin},timeout=5)
                check('anonymous receipt lookup rejects malformed and unknown receipts uniformly',
                      bad_receipt.status_code==unknown_receipt.status_code==404
                      and all(bad_receipt.json().get(field)==unknown_receipt.json().get(field)
                              for field in ('type','title','status','detail','code'))
                      and 'no-store' in unknown_receipt.headers.get('Cache-Control',''))
                check('anonymous receipt lookup still requires the trusted origin',
                      requests.post(status_url,json={'receipt':'A'*43},headers={'Origin':'https://foreign.invalid'},timeout=5).status_code==403)
                unresolved=closing.get(origin+'/api/v1/commands/CLOSE_ACCOUNT/closure_submit_probe_001',timeout=5)
                check('denied closure leaves no visible command effect', unresolved.status_code==404)
                from verify_findings import verify_chromium
                closure_cookie=next(cookie for cookie in closing.cookies if cookie.name=='rr_dev_session')
                verify_chromium(root,env,evidence,'closure-browser.json',{
                    'origin':origin,'cookie':closure_cookie.value,'profile':str(temp/'closure-browser-profile'),
                    'closure':True,
                },check)
            if os.environ.get('RR_CASE_FLOW')=='1':
                stage='case-create';csrf=browser.get(origin+'/api/csrf',timeout=5).json();case_body={'title':'Restart boundary','purposeContext':{'purpose':'Compare two saved sandbox views'},'providerNamespace':{'provider':'stripe','accountId':'acct_demo','sandboxId':'sandbox_demo','livemode':False},'appNamespace':{'systemId':'demo_orders','environmentId':'sandbox'}};headers={'Origin':origin,'X-CSRF-TOKEN':csrf['token'],'Command-Key':'rr08_case_command_0001','Content-Type':'application/json'}
                anonymous=requests.get(origin+'/api/v1/cases',timeout=5);check('anonymous case list is safe problem JSON',anonymous.status_code==401 and anonymous.headers.get('Content-Type','').startswith('application/problem+json') and anonymous.json().get('code')=='unauthenticated')
                missing_csrf=browser.post(origin+'/api/v1/cases',json=case_body,headers={'Origin':origin,'Command-Key':'rr08_case_command_0000'},timeout=5)
                check('missing CSRF denies case creation safely',missing_csrf.status_code==403 and missing_csrf.headers.get('Content-Type','').startswith('application/problem+json'))
                created=browser.post(origin+'/api/v1/cases',json=case_body,headers=headers,timeout=10);check('authenticated create commits authoritative case',created.status_code==201 and created.headers.get('Location','').startswith('/api/v1/cases/') and bool(created.headers.get('ETag')));case=created.json();case_id=case['id'];check('created case preserves exact immutable context',case['purposeContext']==case_body['purposeContext'] and case['namespaces']['provider']==case_body['providerNamespace'] and case['namespaces']['application']==case_body['appNamespace'])
                replay=browser.post(origin+'/api/v1/cases',json=case_body,headers=headers,timeout=10);check('same create command replays one committed effect',replay.status_code==200 and replay.json()['id']==case_id)
                changed=dict(case_body);changed['title']='Changed intent';conflict=browser.post(origin+'/api/v1/cases',json=changed,headers=headers,timeout=10);check('changed intent with same key is safe conflict',conflict.status_code==409 and conflict.json().get('code')=='idempotency_conflict')
                listed=browser.get(origin+'/api/v1/cases',params={'state':'ACTIVE','pageSize':'1'},timeout=5);check('owned bounded list exposes visible page only',listed.status_code==200 and [v['id'] for v in listed.json()['items']]==[case_id] and 'total' not in listed.json())
                foreign=other.get(origin+'/api/v1/cases/'+case_id,timeout=5);check('neighbor case detail is uniform not found',foreign.status_code==404 and foreign.json().get('code')=='not_found')
                command=browser.get(origin+'/api/v1/commands/CREATE_CASE/rr08_case_command_0001',timeout=5);check('lost-response reconciliation resolves original effect',command.status_code==200 and command.json()=={'state':'COMMITTED','effectKind':'CASE','effectId':case_id})
                if os.environ.get('RR_REPLAY_TESTS') == '1':
                    stage = 'case-delete-transport'
                    delete_url = origin + '/api/v1/cases/' + case_id + '/deletions'
                    delete_headers = {**headers, 'Command-Key': 'case_delete_probe_001', 'If-Match': created.headers['ETag']}
                    delete_body = {'expectedGeneration': case['generation'], 'confirm': True}
                    rejected = browser.post(delete_url, json=delete_body, headers={'Origin': origin}, timeout=5)
                    check('destructive case route requires CSRF', rejected.status_code == 403)
                    unavailable = browser.post(delete_url, json=delete_body, headers=delete_headers, timeout=5)
                    check('case deletion requires independent journal adapter',
                          unavailable.status_code == 503 and unavailable.json()['code'] == 'dependency_unavailable'
                          and 'no-store' in unavailable.headers.get('Cache-Control', ''))
                    unresolved = browser.get(origin + '/api/v1/commands/DELETE_CASE/case_delete_probe_001', timeout=5)
                    check('unavailable deletion creates no command effect', unresolved.status_code == 404)
                    check('unavailable deletion preserves case access', browser.get(origin + '/api/v1/cases/' + case_id, timeout=5).status_code == 200)
                if os.environ.get('RR_USAGE_FLOW') == '1':
                    stage = 'workspace-usage'
                    from verify_usage import verify_usage
                    verify_usage(root, env, temp, evidence, origin, browser, other, check)
                if os.environ.get('RR_INTAKE_FLOW')=='1':
                    stage='intake-flow'
                    import hashlib
                    capture='00000000-0000-4000-8000-000000000909';provider_ns=case_body['providerNamespace'];app_ns=case_body['appNamespace']
                    def envelope(role,version,records):return json.dumps({'schemaVersion':'rr-evidence-v1','role':role,'captureId':capture,'providerNamespace':provider_ns,'appNamespace':app_ns,'sourceVersion':version,'exporterVersion':'http-fixture-1','capturedAt':'2026-11-21T05:00:00Z','coverage':'complete','records':records},separators=(',',':')).encode()
                    provider=envelope('provider','2025-09-30.clover',[{'kind':'payment_intent','id':'pi_http','observation':{},'status':'succeeded','amount':'1000','currency':'usd','latestChargeId':'ch_http'},{'kind':'charge','id':'ch_http','observation':{},'paymentIntentId':'pi_http','paid':True,'amount':'1000','currency':'usd'}])
                    application=envelope('application','rr-app-export-v1',[{'kind':'order','id':'order_http','observation':{},'paymentReference':'pi_http','paymentState':'paid','expectedAmount':'1000','expectedCurrency':'usd'}])
                    findings_flow=os.environ.get('RR_FINDINGS_FLOW')=='1'
                    if findings_flow:
                        from verify_findings import financial_fixture, verify_findings
                        provider,application,exact_amount=financial_fixture(root,envelope)
                    else:
                        exact_amount='1000'
                    def upload(key,p=provider,a=application,extra=None,encoding=None):
                        h={'Origin':origin,'X-CSRF-TOKEN':csrf['token'],'Command-Key':key,'X-RR-Provider-SHA256':hashlib.sha256(p).hexdigest(),'X-RR-Application-SHA256':hashlib.sha256(a).hexdigest()}
                        if encoding:h['Content-Encoding']=encoding
                        files=[('provider',('provider.json',p,'application/json')),('application',('application.json',a,'application/json'))]
                        if extra:files.append(('third',('third.json',b'{}','application/json')))
                        return browser.post(origin+'/api/v1/cases/'+case_id+'/intakes',headers=h,files=files,timeout=20)
                    anonymous_intake=requests.post(origin+'/api/v1/cases/'+case_id+'/intakes',files={'provider':('p.json',provider,'application/json'),'application':('a.json',application,'application/json')},timeout=10);check('anonymous intake is denied before receipt',anonymous_intake.status_code in [401,403] and not any(staging.iterdir()))
                    no_csrf=browser.post(origin+'/api/v1/cases/'+case_id+'/intakes',headers={'Origin':origin,'Command-Key':'rr09_http_nocsrf_001','X-RR-Provider-SHA256':hashlib.sha256(provider).hexdigest(),'X-RR-Application-SHA256':hashlib.sha256(application).hexdigest()},files={'provider':('p.json',provider,'application/json'),'application':('a.json',application,'application/json')},timeout=10);check('missing CSRF denies before intake staging',no_csrf.status_code==403 and not any(staging.iterdir()))
                    received=upload('rr09_http_valid_0001');check('authenticated pair returns durable provisional receipt',received.status_code==202 and received.json()['state'] in ['VALIDATION_PENDING','VALIDATING'] and received.headers.get('Location','').endswith('/'+received.json()['id']));intake_id=received.json()['id']
                    for _ in range(100):
                        status=browser.get(origin+'/api/v1/cases/'+case_id+'/intakes/'+intake_id,timeout=5)
                        if status.json()['state'] in ['ACCEPTED','REJECTED','LOST','EXPIRED']:break
                        time.sleep(.1)
                    check('whole pair becomes one accepted immutable input',status.status_code==200 and status.json()['state']=='ACCEPTED' and status.json()['counts']=={'paymentIntents':1,'charges':1,'orders':1} and bool(status.json().get('inputVersionId')))
                    replay_upload=upload('rr09_http_valid_0001');check('equal upload command replays one intake',replay_upload.status_code==200 and replay_upload.json()['id']==intake_id)
                    if os.environ.get('RR_INPUT_FLOW')=='1':
                        stage='input-review-flow';input_id=status.json()['inputVersionId']
                        command=browser.get(origin+'/api/v1/commands/UPLOAD_INTAKE/rr09_http_valid_0001',timeout=5);check('lost upload response reconciles to the committed intake',command.status_code==200 and command.json()=={'state':'COMMITTED','effectKind':'INTAKE','effectId':intake_id})
                        inputs=browser.get(origin+'/api/v1/cases/'+case_id+'/inputs',params={'pageSize':'1'},timeout=5);check('accepted input history is bounded and excludes provisional receipts',inputs.status_code==200 and len(inputs.json()['items'])==1 and inputs.json().get('nextCursor') is None)
                        descriptor=inputs.json()['items'][0];check('input descriptor preserves exact identity versions digests and string counts',descriptor['id']==input_id and descriptor['versions']=={'normalizerVersion':'stripe-card-order-normalizer-v1'} and descriptor['digests']=={'provider':hashlib.sha256(provider).hexdigest(),'application':hashlib.sha256(application).hexdigest()} and descriptor['counts']=={'paymentIntents':'1','charges':'1','orders':'1'})
                        detail=browser.get(origin+'/api/v1/cases/'+case_id+'/inputs/'+input_id,timeout=5);check('accepted input detail is immutable and authoritative',detail.status_code==200 and detail.json()==descriptor)
                        first=browser.get(origin+'/api/v1/cases/'+case_id+'/inputs/'+input_id+'/records',params={'pageSize':'1'},timeout=5);first_body=first.json();check('record page returns source locator and opaque continuation',first.status_code==200 and first_body['items'][0]['record']['id']=='pi_http' and first_body['items'][0]['record']['amount']==exact_amount and first_body['items'][0]['source']=={'artifactRole':'provider','recordIndex':0,'fieldPointer':'/records/0'} and bool(first_body.get('nextCursor')))
                        second=browser.get(origin+'/api/v1/cases/'+case_id+'/inputs/'+input_id+'/records',params={'pageSize':'1','cursor':first_body['nextCursor']},timeout=5);check('record keyset continuation has stable source order',second.status_code==200 and second.json()['items'][0]['record']['id']=='ch_http' and bool(second.json().get('nextCursor')))
                        tampered=browser.get(origin+'/api/v1/cases/'+case_id+'/inputs/'+input_id+'/records',params={'pageSize':'1','cursor':first_body['nextCursor'][:-1]+('A' if first_body['nextCursor'][-1]!='A' else 'B')},timeout=5);check('tampered input cursor fails closed',tampered.status_code==400 and tampered.json().get('code')=='invalid_cursor')
                        foreign_input=other.get(origin+'/api/v1/cases/'+case_id+'/inputs/'+input_id,timeout=5);check('neighbor account cannot infer accepted input',foreign_input.status_code==404 and foreign_input.json().get('code')=='not_found')
                        raw=browser.get(origin+'/api/v1/cases/'+case_id+'/inputs/'+input_id+'/raw',timeout=5);check('accepted raw evidence has no download route',raw.status_code==404)
                        if os.environ.get('RR_RUN_FLOW')=='1':
                            stage='run-flow';config={'flowDeclarations':{name:None for name in ['oneTime','fullOriginal','automaticCapture','noAdjustments','noSubscription','noConnect','noSplit']}}
                            if findings_flow:
                                config={'flowDeclarations':dict.fromkeys(config['flowDeclarations'],True),'graceUs':'60000000'}
                            review={'inputVersionId':input_id,'inputDigests':descriptor['digests'],'normalizerVersion':descriptor['versions']['normalizerVersion'],'namespaces':descriptor['namespaces'],'captureContext':descriptor['captureContext'],'rulesVersion':'stripe-card-order-v1','currencyVersion':'rr-currency-v1','config':config}
                            run_body={'inputVersionId':input_id,'inputDigests':descriptor['digests'],'reviewDigest':hashlib.sha256(run_canonical('rr.review.v1','Review',review)).hexdigest(),'rulesVersion':'stripe-card-order-v1','currencyVersion':'rr-currency-v1','normalizerVersion':descriptor['versions']['normalizerVersion'],'config':config}
                            run_headers={'Origin':origin,'X-CSRF-TOKEN':csrf['token'],'Command-Key':'rr11_run_command_0001','Content-Type':'application/json'}
                            anonymous_run=requests.post(origin+'/api/v1/cases/'+case_id+'/runs',json=run_body,headers={'Origin':origin,'Command-Key':'rr11_anonymous_0001'},timeout=5);check('anonymous run request is denied before admission',anonymous_run.status_code in [401,403] and anonymous_run.headers.get('Content-Type','').startswith('application/problem+json') and anonymous_run.json().get('code') in ['unauthenticated','csrf_failed'])
                            missing_run_csrf=browser.post(origin+'/api/v1/cases/'+case_id+'/runs',json=run_body,headers={'Origin':origin,'Command-Key':'rr11_missing_csrf_001'},timeout=5);check('missing CSRF denies run admission',missing_run_csrf.status_code==403)
                            if os.environ.get('RR_USAGE_FLOW') == '1':
                                from verify_usage import start_with_usage_checks
                                started = start_with_usage_checks(env, origin, origin+'/api/v1/cases/'+case_id,
                                                                  browser, run_body, run_headers, run, check)
                            else:
                                started=browser.post(origin+'/api/v1/cases/'+case_id+'/runs',json=run_body,headers=run_headers,timeout=10)
                            check('frozen run and durable task are atomically accepted',started.status_code==202 and started.headers.get('Location','').endswith('/'+started.json()['id']) and started.json()['inputVersionId']==input_id and started.json()['state']=='QUEUED');run_id=started.json()['id']
                            replay_run=browser.post(origin+'/api/v1/cases/'+case_id+'/runs',json=run_body,headers=run_headers,timeout=10);check('equal start command replays one logical run',replay_run.status_code==200 and replay_run.json()['id']==run_id)
                            changed_run=json.loads(json.dumps(run_body));changed_run['config']['flowDeclarations']['oneTime']=not findings_flow;conflict_run=browser.post(origin+'/api/v1/cases/'+case_id+'/runs',json=changed_run,headers=run_headers,timeout=10);check('changed start intent with same key is safe conflict',conflict_run.status_code==409 and conflict_run.json().get('code')=='idempotency_conflict')
                            for _ in range(100):
                                run_status=browser.get(origin+'/api/v1/cases/'+case_id+'/runs/'+run_id,timeout=5)
                                if run_status.json()['state'] not in ['QUEUED','RUNNING','RETRY_WAIT']:break
                                time.sleep(.1)
                            if os.environ.get('RR_OUTPUT_FLOW')=='1':
                                summary=run_status.json().get('summary',{})
                                (evidence/'run-status.json').write_text(json.dumps(run_status.json(),indent=2)+'\n',encoding='utf-8')
                                check('polled worker atomically publishes one complete sealed summary',run_status.status_code==200 and run_status.json()['state']=='PUBLISHED' and run_status.json()['attemptCount']==1 and summary.get('inputCounts')=={'paymentIntents':'1','charges':'1','orders':'1'} and summary.get('findingCount')=='3' and set(summary.get('checks',{}))=={'state','currency','amount'})
                                if os.environ.get('RR_USAGE_FLOW') == '1':
                                    usage = browser.get(origin+'/api/v1/workspace/usage', timeout=5).json()
                                    check('published analysis releases the real run reservation and reports remaining bytes',
                                          usage['reservedBytes']=='0' and int(usage['availableBytes'])==int(usage['quotaBytes'])-int(usage['usedBytes']))
                            else:
                                check('polled worker owns one terminal attempt',run_status.status_code==200 and run_status.json()['state'] in ['PUBLISHED','FAILED'] and run_status.json()['attemptCount']==1)
                            run_list=browser.get(origin+'/api/v1/cases/'+case_id+'/runs',params={'pageSize':'1'},timeout=5);check('run history is bounded and authoritative',run_list.status_code==200 and [item['id'] for item in run_list.json()['items']]==[run_id] and 'total' not in run_list.json())
                            foreign_run=other.get(origin+'/api/v1/cases/'+case_id+'/runs/'+run_id,timeout=5);check('neighbor account cannot infer a run',foreign_run.status_code==404 and foreign_run.json().get('code')=='not_found')
                            run_command=browser.get(origin+'/api/v1/commands/START_RUN/rr11_run_command_0001',timeout=5);check('lost run response reconciles to committed effect',run_command.status_code==200 and run_command.json()=={'state':'COMMITTED','effectKind':'RUN','effectId':run_id})
                            if findings_flow:
                                stage='findings-flow'
                                verify_findings(root,env,temp,evidence,origin,case_id,run_id,input_id,browser,other,check,run_status.json(),review,run_body,run_headers,run_canonical,login,BrowserSession)
                                if extra_users:
                                    # The long workload uses separate users. Reset the original
                                    # fixture session before the remaining lifecycle assertions.
                                    browser.cookies.clear()
                                    signed_in,_=login(browser,'alice')
                                    resumed=browser.get(origin+'/api/session',timeout=5)
                                    check('original synthetic account signs in again after the workload',
                                        redirects(signed_in,'/cases') and resumed.status_code==200
                                        and resumed.json()['workspaceId']==alice['workspaceId'])
                                    csrf=browser.get(origin+'/api/csrf',timeout=5).json()
                            if os.environ.get('RR_HISTORY_FLOW')=='1':
                                stage='history-flow'
                                from verify_history import verify_history
                                verify_history(root,env,temp,evidence,origin,case_id,run_id,descriptor,browser,other,
                                               check,run_status.json(),run_headers,run_canonical,upload,provider,
                                               application,login,BrowserSession)
                    malformed=application[:-2]+b'x}';invalid=upload('rr09_http_invalid_001',a=malformed)
                    check('late-invalid complete pair receives a trackable receipt',invalid.status_code==202);invalid_id=invalid.json()['id']
                    for _ in range(100):
                        invalid_status=browser.get(origin+'/api/v1/cases/'+case_id+'/intakes/'+invalid_id,timeout=5)
                        if invalid_status.json()['state'] in ['REJECTED','LOST','EXPIRED']:break
                        time.sleep(.1)
                    check('late invalid pair rejects without false input success',invalid_status.json()['state']=='REJECTED' and 'inputVersionId' not in invalid_status.json())
                    third=upload('rr09_http_third_0001',extra=True);check('third multipart part is rejected',third.status_code==400 and third.json().get('code')=='invalid_intake')
                    compressed=upload('rr09_http_encoded_001',encoding='gzip');check('compressed transport is rejected before staging',compressed.status_code==400 and compressed.json().get('code')=='invalid_intake')
                    for _ in range(30):
                        if not any(staging.iterdir()):break
                        time.sleep(.1)
                    check('accepted rejected and malformed staging is physically removed',not any(staging.iterdir()))
                    if os.environ.get('RR_USAGE_FLOW') == '1':
                        stage = 'case-settings'
                        from verify_usage import verify_case_settings
                        verify_case_settings(root, env, temp, evidence, origin, case_id, run_id, descriptor, run_status.json(),
                                             browser, other, check, run_body, run_headers, upload)
                stage='case-restart';app.terminate();app.wait(timeout=15);logfile.close()
                owned_database=env.get('RR_TEST_DB_CONTAINER','');label=run(['docker','inspect',owned_database,'--format','{{ index .Config.Labels "dev.reconrail.test" }}']);check('exit verifier targets the owned disposable database',label==owned_database)
                exit_sql="WITH exited AS (UPDATE rr.runtime_incarnation r SET state='EXITED',updated_at=CURRENT_TIMESTAMP,row_version=row_version+1 WHERE state='READY' AND NOT EXISTS (SELECT 1 FROM rr.case_execution_slot s WHERE s.runtime_id=r.runtime_id) RETURNING 1) SELECT count(*) FROM exited;"
                exited=run(['docker','exec','-i',owned_database,'psql','-X','-tA','-v','ON_ERROR_STOP=1','-U','postgres','-d','reconrail','-c',exit_sql]);check('observed predecessor exit is recorded before restart',exited=='1')
                app,logfile=start_application('oidc-app-restart.log');check('restart invalidates old private session',browser.get(origin+'/api/session',timeout=5).status_code==401)
                restarted=BrowserSession();response,_=login(restarted,'alice');check('reauthentication succeeds after restart',response.status_code in [302,303] and redirects(response,'/cases'));reopened=restarted.get(origin+'/api/v1/cases/'+case_id,timeout=5);check('durable case reopens after application restart',reopened.status_code==200 and reopened.json()['id']==case_id and reopened.json()['namespaces']==case['namespaces'])
                closure_browser=BrowserSession();response,_=login(closure_browser,'alice');check('independent session is active before closure probe',response.status_code in [302,303] and closure_browser.get(origin+'/api/session',timeout=5).status_code==200)
                browser=restarted
            stage='wrong-subject-reauthentication'
            cookie_before=next(c.value for c in browser.cookies if c.name=='rr_dev_session')
            for cookie in list(browser.cookies):
                if cookie.path.startswith('/realms/'):
                    browser.cookies.clear(cookie.domain,cookie.path,cookie.name)
            r,_=login(browser,'bob')
            check('different verified subject cannot reauthenticate an existing account',redirects(r,'/sign-in?error=login'))
            still=browser.get(origin+'/api/session',timeout=5)
            check('wrong subject leaves original authority and session ID unchanged',still.status_code==200 and still.json()['accountId']==alice['accountId'] and cookie_before==next(c.value for c in browser.cookies if c.name=='rr_dev_session'))
            for mutation in ['nonce','pkce']:
                stage='wrong-'+mutation;attack=BrowserSession();r,_=login(attack,'alice',mutation);check('wrong '+mutation+' proof denied',redirects(r,'/sign-in?error=login') and attack.get(origin+'/api/session',timeout=5).status_code==401)
            stage='csrf';csrf=browser.get(origin+'/api/csrf',timeout=5).json();check('CSRF token bootstrap',csrf.get('headerName')=='X-CSRF-TOKEN')
            check('missing CSRF denies logout',browser.post(origin+'/api/auth/logout',headers={'Origin':origin},timeout=5).status_code==403)
            check('cross-origin logout denied',browser.post(origin+'/api/auth/logout',headers={'Origin':'http://foreign.invalid','X-CSRF-TOKEN':csrf['token']},timeout=5).status_code==403)
            check('failed requests preserve session',browser.get(origin+'/api/session',timeout=5).status_code==200)
            stage='idp-outage';run(['docker','stop',container]);container=None
            check('local session survives IdP outage',browser.get(origin+'/api/session',timeout=5).status_code==200)
            logout=browser.post(origin+'/api/auth/logout',headers={'Origin':origin,'X-CSRF-TOKEN':csrf['token']},timeout=5);check('local logout succeeds during IdP outage',logout.status_code==204)
            check('logout removes local authority',browser.get(origin+'/api/session',timeout=5).status_code==401)
            if os.environ.get('RR_CASE_FLOW')=='1':
                stage='case-closure';owned_container=env.get('RR_TEST_DB_CONTAINER','');label=run(['docker','inspect',owned_container,'--format','{{ index .Config.Labels "dev.reconrail.test" }}']);check('closure mutation targets owned disposable database',label==owned_container)
                if os.environ.get('RR_REPLAY_TESTS')=='1':
                    sql=f"UPDATE rr.case_record SET state='DENY_PENDING' WHERE workspace_id='{alice['workspaceId']}' AND case_id='{case_id}';"
                    run(['docker','exec','-i',owned_container,'psql','-X','-v','ON_ERROR_STOP=1','-U','postgres','-d','reconrail','-c',sql])
                    commands=[('CREATE_CASE','rr08_case_command_0001'),('PATCH_CASE','rr15_patch_edit_01'),
                              ('UPLOAD_INTAKE','rr09_http_valid_0001'),('START_RUN','rr11_run_command_0001')]
                    hidden=[closure_browser.get(origin+f'/api/v1/commands/{action}/{key}',timeout=5) for action,key in commands]
                    check('pending case suppresses previous owned command effects',all(result.status_code==404
                          and result.json()['code']=='not_found' for result in hidden))
                sql="UPDATE rr.account SET state='CLOSED',generation=generation+1,closed_at=CURRENT_TIMESTAMP WHERE account_id='"+alice['accountId']+"';";run(['docker','exec','-i',owned_container,'psql','-X','-v','ON_ERROR_STOP=1','-U','postgres','-d','reconrail','-c',sql])
                closed_detail=closure_browser.get(origin+'/api/v1/cases/'+case_id,timeout=5);closed_list=closure_browser.get(origin+'/api/v1/cases',timeout=5);check('closed account cannot read detail or infer list count',closed_detail.status_code==401 and closed_list.status_code==401 and closed_detail.json().get('code')=='unauthenticated' and closed_list.json().get('code')=='unauthenticated')
    except Exception as error:
        if container:
            logs=subprocess.run(['docker','logs','--tail','400',container],capture_output=True,text=True,timeout=30)
            (evidence/'oidc-container.log').write_text(logs.stdout+logs.stderr,encoding='utf-8')
        diagnostic=str(error) if isinstance(error,RuntimeError) and str(error).startswith(('Missing callback','Assertion failed','Auth application','IdP readiness','IdP container')) else type(error).__name__
        (evidence/'oidc-failure.json').write_text(json.dumps({'stage':stage,'reason':diagnostic}))
        raise RuntimeError('OIDC integration failed at stage: '+stage) from None
    finally:
        if app:
            if app.poll() is None:
                app.terminate()
                try:app.wait(timeout=15)
                except subprocess.TimeoutExpired:app.kill();app.wait(timeout=10)
            logfile.close()
        if container:run(['docker','rm','--force',container])
        (evidence/'oidc-checks.json').write_text(json.dumps({'checks':checks,'stage':stage,'image':IMAGE,'owned_app_exited':app is None or app.poll() is not None},indent=2)+'\n')
