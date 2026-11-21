import { describe,expect,it,vi } from 'vitest';
import { CaseTransport } from './case-transport';
import { SessionTransport } from './session-transport';

const view={id:'00000000-0000-4000-8000-000000000801',title:'Fresh case',purposeContext:{purpose:'Review'},namespaces:{provider:{provider:'stripe' as const,accountId:'acct_demo',sandboxId:'sandbox',livemode:false as const},application:{systemId:'orders',environmentId:'test'}},state:'ACTIVE' as const,generation:'1',createdAt:'2026-11-21T05:00:00Z',updatedAt:'2026-11-21T05:00:00Z'};
const command={title:'Fresh case',purposeContext:{purpose:'Review'},providerNamespace:view.namespaces.provider,appNamespace:view.namespaces.application};

describe('private case transport',()=>{
  it('sends a fresh CSRF token and stable command identity',async()=>{
    const request=vi.fn().mockResolvedValueOnce(Response.json({token:'csrf',headerName:'X-CSRF-TOKEN'})).mockResolvedValueOnce(Response.json(view,{status:201}));
    const session=new SessionTransport(vi.fn(),request);const api=new CaseTransport(session,request);
    expect((await api.create(command,'case_command_0001')).id).toBe(view.id);
    expect(request).toHaveBeenNthCalledWith(2,'/api/v1/cases',expect.objectContaining({method:'POST',credentials:'same-origin',headers:expect.objectContaining({'Command-Key':'case_command_0001','X-CSRF-TOKEN':'csrf'})}));
  });
  it('reconciles a lost create response before showing success',async()=>{
    const request=vi.fn().mockResolvedValueOnce(Response.json({token:'csrf',headerName:'X-CSRF-TOKEN'})).mockRejectedValueOnce(new TypeError('network lost')).mockResolvedValueOnce(Response.json({state:'COMMITTED',effectKind:'CASE',effectId:view.id})).mockResolvedValueOnce(Response.json(view));
    const api=new CaseTransport(new SessionTransport(vi.fn(),request),request);
    expect((await api.create(command,'case_command_0002')).id).toBe(view.id);
    expect(request).toHaveBeenNthCalledWith(3,'/api/v1/commands/CREATE_CASE/case_command_0002',expect.objectContaining({cache:'no-store'}));
  });
  it('clears all private state on an unauthenticated response',async()=>{
    const clear=vi.fn();const request=vi.fn().mockResolvedValue(new Response(JSON.stringify({code:'unauthenticated'}),{status:401,headers:{'content-type':'application/problem+json'}}));const session=new SessionTransport(clear,request);const api=new CaseTransport(session,request);
    await expect(api.list('ACTIVE')).rejects.toMatchObject({status:401,code:'unauthenticated'});expect(clear).toHaveBeenCalledOnce();
  });
});
