import { canonical,type Layouts } from './canonical-codec';
import { ApiFailure } from './case-transport';
import type { InputView, RecordView } from './input-transport';
import type { SessionTransport } from './session-transport';

export type Tri=boolean|null;
export type RunConfig={graceUs?:string|null;freshnessLimitUs?:string|null;flowDeclarations:{oneTime:Tri;fullOriginal:Tri;automaticCapture:Tri;noAdjustments:Tri;noSubscription:Tri;noConnect:Tri;noSplit:Tri}};
export type RunState='QUEUED'|'RUNNING'|'RETRY_WAIT'|'PUBLISHED'|'FAILED'|'EXPIRED'|'SUPPRESSED';
export type CheckCounts={eligible:string;consistent:string;discrepancy:string;moreEvidenceNeeded:string;unsupported:string;ambiguous:string};
export type RunSummary={inputCounts:{paymentIntents:string;charges:string;orders:string};checks:{state:CheckCounts;currency:CheckCounts;amount:CheckCounts};findingCount:string;qualifiers:string[]};
export type RunView={id:string;inputVersionId:string;rulesVersion:string;currencyVersion:string;normalizerVersion:string;configDigest:string;referenceAt:string;state:RunState;attemptCount:number;requestedAt:string;deadlineAt:string;summary?:RunSummary};
export type RunPage={items:RunView[];nextCursor?:string};
export const classifications = ['CONSISTENT','DISCREPANCY','MORE_EVIDENCE_NEEDED','UNSUPPORTED','AMBIGUOUS'] as const;
export const ruleIds = ['DOM-F-001','DOM-F-002','DOM-F-003'] as const;
export const subjectKinds = ['PAYMENT_INTENT','CHARGE','ORDER'] as const;
export type FindingFilters = {classification?: string; ruleId?: string; subjectKind?: string};
export type FindingItem = {id: string; ruleId: string; classification: string; subjectKind: string;
  subjectId: string; explanationCode: string; qualifiers: string[]};
export type Finding = FindingItem & {sourceRefs: RecordView['source'][]; observedValues: Record<string, string | null>;
  sourceRecords: RecordView[]; ruleContext: Pick<RunView,'inputVersionId'|'rulesVersion'|'currencyVersion'|'normalizerVersion'|'configDigest'|'referenceAt'> & {config: RunConfig}};
export type FindingPage = {items: FindingItem[]; nextCursor?: string};
const field=(name:string,type:string,nullable=false)=>({name,type,required:true,nullable});
const layouts:Layouts={
  Digests:[field('provider','hexbytes'),field('application','hexbytes')],
  ProviderNamespace:[field('provider','text'),field('accountId','text'),field('sandboxId','text'),field('livemode','boolean')],
  AppNamespace:[field('systemId','text'),field('environmentId','text')],
  Namespaces:[field('provider','object:ProviderNamespace'),field('application','object:AppNamespace')],
  CaptureContext:['captureId','providerCapturedAt','applicationCapturedAt','providerCoverage','applicationCoverage','providerSourceVersion','applicationSourceVersion','providerExporterVersion','applicationExporterVersion'].map(name=>field(name,name==='captureId'?'uuid':name.endsWith('At')?'timestamp':'text')),
  FlowDeclarations:['oneTime','fullOriginal','automaticCapture','noAdjustments','noSubscription','noConnect','noSplit'].map(name=>field(name,'boolean',true)),
  RunConfig:[{name:'graceUs',type:'integer',required:false,nullable:true},{name:'freshnessLimitUs',type:'integer',required:false,nullable:true},field('flowDeclarations','object:FlowDeclarations')],
  Review:[field('inputVersionId','uuid'),field('inputDigests','object:Digests'),field('normalizerVersion','text'),field('namespaces','object:Namespaces'),field('captureContext','object:CaptureContext'),field('rulesVersion','text'),field('currencyVersion','text'),field('config','object:RunConfig'),{name:'referenceAt',type:'timestamp',required:false,nullable:false}],
};
const hex=(bytes:ArrayBuffer)=>Array.from(new Uint8Array(bytes),v=>v.toString(16).padStart(2,'0')).join('');

export class RunTransport{
  constructor(private session:SessionTransport,private request:typeof fetch=(input,init)=>fetch(input,init)){}
  async start(caseId:string,input:InputView,config:RunConfig,key:string=crypto.randomUUID()):Promise<RunView>{
    const review={inputVersionId:input.id,inputDigests:input.digests,normalizerVersion:input.versions.normalizerVersion,namespaces:input.namespaces,captureContext:input.captureContext,rulesVersion:'stripe-card-order-v1',currencyVersion:'rr-currency-v1',config};
    const reviewBytes=canonical('rr.review.v1','Review',review,layouts);const reviewDigest=await crypto.subtle.digest('SHA-256',reviewBytes.slice().buffer as ArrayBuffer).then(hex);
    const body={inputVersionId:input.id,inputDigests:input.digests,reviewDigest,rulesVersion:'stripe-card-order-v1',currencyVersion:'rr-currency-v1',normalizerVersion:input.versions.normalizerVersion,config};
    const csrf=await this.json<{token:string;headerName:string}>(await this.request('/api/csrf',{credentials:'same-origin',cache:'no-store'}));if(csrf.headerName!=='X-CSRF-TOKEN')throw new ApiFailure(503,'dependency_unavailable');
    try{return await this.json<RunView>(await this.request(`/api/v1/cases/${encodeURIComponent(caseId)}/runs`,{method:'POST',credentials:'same-origin',cache:'no-store',headers:{'Content-Type':'application/json','Command-Key':key,'X-CSRF-TOKEN':csrf.token},body:JSON.stringify(body)}));}
    catch(error){if(error instanceof ApiFailure)throw error;try{const effect=await this.json<{state:string;effectKind:string;effectId?:string}>(await this.request(`/api/v1/commands/START_RUN/${encodeURIComponent(key)}`,{credentials:'same-origin',cache:'no-store'}));if(effect.state==='COMMITTED'&&effect.effectKind==='RUN'&&effect.effectId)return this.detail(caseId,effect.effectId);}catch(reconcile){if(reconcile instanceof ApiFailure&&reconcile.status!==404)throw reconcile;}throw new ApiFailure(503,'command_pending');}
  }
  detail(caseId:string,runId:string,signal?:AbortSignal){
    return this.read<RunView>(this.runPath(caseId,runId), signal);
  }
  findings(caseId: string, runId: string, filters: FindingFilters, cursor: string | undefined, signal: AbortSignal) {
    const query = new URLSearchParams({pageSize: '20'});
    for (const [name,value] of Object.entries(filters)) if (value) query.set(name,value);
    if (cursor) query.set('cursor',cursor);
    return this.read<FindingPage>(`${this.runPath(caseId,runId)}/findings?${query}`, signal);
  }
  finding(caseId: string, runId: string, findingId: string, signal: AbortSignal) {
    return this.read<Finding>(`${this.runPath(caseId,runId)}/findings/${encodeURIComponent(findingId)}`, signal);
  }
  private runPath(caseId: string, runId: string) {
    return `/api/v1/cases/${encodeURIComponent(caseId)}/runs/${encodeURIComponent(runId)}`;
  }
  private read<T>(path: string, signal?: AbortSignal) {
    return this.session.privateRead(signal, async current => {
      const response = await this.request(path,{credentials:'same-origin',cache:'no-store',signal:current});
      current.throwIfAborted();
      return this.json<T>(response);
    });
  }
  list(caseId:string,pageSize=20,cursor?:string){const q=new URLSearchParams({pageSize:String(pageSize)});if(cursor)q.set('cursor',cursor);return this.json<RunPage>(this.request(`/api/v1/cases/${encodeURIComponent(caseId)}/runs?${q}`,{credentials:'same-origin',cache:'no-store'}));}
  private async json<T>(value:Promise<Response>|Response){const response=await value;if(response.status===401){this.session.invalidate();throw new ApiFailure(401,'unauthenticated');}if(!response.ok){let code='internal_error';try{const body=await response.json() as {code?:string};if(body.code)code=body.code;}catch{/* safe fallback */}throw new ApiFailure(response.status,code);}return response.json() as Promise<T>;}
}
