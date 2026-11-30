import type { SessionTransport } from './session-transport';

export type CaseView = {
  id:string; title:string|null; purposeContext:{purpose?:string};
  namespaces:{provider:{provider:'stripe';accountId:string;sandboxId:string;livemode:false};application:{systemId:string;environmentId:string}};
  state:'ACTIVE'|'ARCHIVED';generation:string;createdAt:string;updatedAt:string;
};
export type CasePage = {items:CaseView[];nextCursor?:string};
export type CreateCase = {title?:string;purposeContext:{purpose?:string};providerNamespace:{provider:'stripe';accountId:string;sandboxId:string;livemode:false};appNamespace:{systemId:string;environmentId:string}};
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
