import type { SessionTransport } from './session-transport';

export type CaseView = {
  id:string; title:string|null; purposeContext:{purpose?:string};
  namespaces:{provider:{provider:'stripe';accountId:string;sandboxId:string;livemode:false};application:{systemId:string;environmentId:string}};
  state:'ACTIVE'|'ARCHIVED';generation:string;createdAt:string;updatedAt:string;
};
export type CasePage = {items:CaseView[];nextCursor?:string};
export type WorkspaceUsage = {
  quotaBytes:string; usedBytes:string; reservedBytes:string; availableBytes:string;
  accountingVersion:string; observedAt:string;
};
export type CreateCase = {title?:string;purposeContext:{purpose?:string};providerNamespace:{provider:'stripe';accountId:string;sandboxId:string;livemode:false};appNamespace:{systemId:string;environmentId:string}};
export type PatchCase = { title?: string | null; purposeContext?: { purpose?: string }; state?: CaseView['state'] };
export type CaseRevision = { value: CaseView; etag: string };
export type CaseOperation = {
  id: string;
  phase: 'PREPARING' | 'JOURNALED' | 'FENCED' | 'CLEANING' | 'ACTIVE_DATA_REMOVED' | 'RETIREMENT_PENDING' | 'RETIRED';
  deadlineBase: string;
  activeRemovedAt?: string;
  retiredAt?: string;
  retentionBreach: boolean;
};
export type DeleteCaseIntent = { id: string; generation: string; etag: string; key: string };
export class ApiFailure extends Error { constructor(readonly status:number,readonly code:string){super(code);} }

export class CaseTransport {
  constructor(private session:SessionTransport,private request:typeof fetch=(input,init)=>fetch(input,init)){}
  async list(state:'ACTIVE'|'ARCHIVED',pageSize=20,cursor?:string):Promise<CasePage>{
    const query=new URLSearchParams({state,pageSize:String(pageSize)});if(cursor)query.set('cursor',cursor);
    return this.json<CasePage>(await this.request('/api/v1/cases?'+query,{credentials:'same-origin',cache:'no-store'}));
  }
  detail(id:string, signal?:AbortSignal):Promise<CaseView>{
    return this.session.privateRead(signal, async current => {
      const response = await this.request('/api/v1/cases/'+encodeURIComponent(id),
        {credentials:'same-origin',cache:'no-store',signal:current});
      current.throwIfAborted();
      return this.json<CaseView>(response);
    });
  }
  usage(signal?:AbortSignal):Promise<WorkspaceUsage>{
    return this.session.privateRead(signal, async current => {
      const response = await this.request('/api/v1/workspace/usage',
        {credentials:'same-origin',cache:'no-store',signal:current});
      current.throwIfAborted();
      return this.json<WorkspaceUsage>(response);
    });
  }
  revision(id: string, signal?: AbortSignal): Promise<CaseRevision> {
    return this.session.privateRead(signal, async current =>
      this.withRevision(await this.request('/api/v1/cases/' + encodeURIComponent(id),
        { credentials: 'same-origin', cache: 'no-store', signal: current }), current));
  }
  deleteCase(intent: DeleteCaseIntent, signal: AbortSignal): Promise<CaseOperation> {
    return this.session.privateRead(signal, async current => {
      const csrf = await this.json<{token: string; headerName: string}>(await this.request('/api/csrf',
        { credentials: 'same-origin', cache: 'no-store', signal: current }));
      if (csrf.headerName !== 'X-CSRF-TOKEN') throw new ApiFailure(503, 'dependency_unavailable');
      const response = await this.request('/api/v1/cases/' + encodeURIComponent(intent.id) + '/deletions', {
        method: 'POST', credentials: 'same-origin', cache: 'no-store', signal: current,
        headers: { 'Content-Type': 'application/json', 'X-CSRF-TOKEN': csrf.token, 'If-Match': intent.etag,
          'Command-Key': intent.key },
        body: JSON.stringify({ expectedGeneration: intent.generation, confirm: true }),
      });
      return this.json<CaseOperation>(response);
    });
  }
  operation(id: string, signal: AbortSignal): Promise<CaseOperation> {
    return this.session.privateRead(signal, async current => this.json<CaseOperation>(await this.request(
      '/api/v1/operations/' + encodeURIComponent(id), { credentials: 'same-origin', cache: 'no-store', signal: current })));
  }
  deletionEffect(key: string, signal: AbortSignal): Promise<{state: string; effectKind: string; effectId: string}> {
    return this.session.privateRead(signal, async current => this.json(await this.request(
      '/api/v1/commands/DELETE_CASE/' + encodeURIComponent(key), { credentials: 'same-origin', cache: 'no-store', signal: current })));
  }
  patch(id: string, change: PatchCase, etag: string, key: string, signal?: AbortSignal): Promise<CaseRevision> {
    return this.session.privateRead(signal, async current => {
      const csrf = await this.json<{ token: string; headerName: string }>(await this.request('/api/csrf',
        { credentials: 'same-origin', cache: 'no-store', signal: current }));
      current.throwIfAborted();
      if (csrf.headerName !== 'X-CSRF-TOKEN') throw new ApiFailure(503, 'dependency_unavailable');
      let response: Response;
      try {
        response = await this.request('/api/v1/cases/' + encodeURIComponent(id), {
          method: 'PATCH', credentials: 'same-origin', cache: 'no-store', signal: current,
          headers: { 'Content-Type': 'application/json', 'X-CSRF-TOKEN': csrf.token, 'If-Match': etag, 'Command-Key': key },
          body: JSON.stringify(change),
        });
      } catch {
        current.throwIfAborted();
        return this.reconcilePatch(id, key, current);
      }
      current.throwIfAborted();
      if (response.status >= 500) return this.reconcilePatch(id, key, current);
      if (response.ok && !response.headers.has('ETag')) {
        const effect = await this.json<{ state: string; effectKind: string; effectId?: string }>(response);
        if (effect.state === 'COMMITTED' && effect.effectKind === 'CASE' && effect.effectId === id)
          return this.revision(id, current);
        throw new ApiFailure(503, 'command_pending');
      }
      return this.withRevision(response, current);
    });
  }
  private async reconcilePatch(id: string, key: string, signal: AbortSignal): Promise<CaseRevision> {
    try {
      const response = await this.request('/api/v1/commands/PATCH_CASE/' + encodeURIComponent(key),
        { credentials: 'same-origin', cache: 'no-store', signal });
      signal.throwIfAborted();
      const effect = await this.json<{ state: string; effectKind: string; effectId?: string }>(response);
      if (effect.state === 'COMMITTED' && effect.effectKind === 'CASE' && effect.effectId === id)
        return await this.revision(id, signal);
    } catch (error) {
      signal.throwIfAborted();
      if (error instanceof ApiFailure && error.status === 401) throw error;
    }
    throw new ApiFailure(503, 'command_pending');
  }
  private async withRevision(response: Response, signal: AbortSignal): Promise<CaseRevision> {
    signal.throwIfAborted();
    const value = await this.json<CaseView>(response);
    const etag = response.headers.get('ETag');
    if (!etag || !/^"[A-Za-z0-9_-]+"$/.test(etag)) throw new ApiFailure(503, 'dependency_unavailable');
    return { value, etag };
  }
  async create(command:CreateCase,key:string):Promise<CaseView>{
    const csrf=await this.json<{token:string;headerName:string}>(await this.request('/api/csrf',{credentials:'same-origin',cache:'no-store'}));
    if(csrf.headerName!=='X-CSRF-TOKEN')throw new ApiFailure(503,'dependency_unavailable');
    try{
      const response=await this.request('/api/v1/cases',{method:'POST',credentials:'same-origin',cache:'no-store',headers:{'Content-Type':'application/json','Command-Key':key,'X-CSRF-TOKEN':csrf.token},body:JSON.stringify(command)});
      return await this.json<CaseView>(response);
    }catch(error){
      if(error instanceof ApiFailure)throw error;
      const outcome=await this.json<{state:string;effectKind:string;effectId?:string}>(await this.request('/api/v1/commands/CREATE_CASE/'+encodeURIComponent(key),{credentials:'same-origin',cache:'no-store'}));
      if(outcome.state==='COMMITTED'&&outcome.effectKind==='CASE'&&outcome.effectId)return this.detail(outcome.effectId);
      throw new ApiFailure(503,'command_pending');
    }
  }
  private async json<T>(response:Response):Promise<T>{
    if(response.status===401){this.session.invalidate();throw new ApiFailure(401,'unauthenticated');}
    if(!response.ok){let code='internal_error';try{const body=await response.json() as {code?:string};if(body.code)code=body.code;}catch{/* safe fallback */}throw new ApiFailure(response.status,code);}
    return response.json() as Promise<T>;
  }
}
