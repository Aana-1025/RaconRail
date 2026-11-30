import { fireEvent,render,screen,waitFor } from '@testing-library/react';
import { QueryClient,QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter,Route,Routes } from 'react-router';
import { describe,expect,it,vi } from 'vitest';
import { CaseTransport } from './case-transport';
import { SessionTransport } from './session-transport';
import { CaseDetailPage,CasesHome,CreateCasePage,PrivateRoute } from './cases';

const session={accountId:'00000000-0000-4000-8000-000000000801',workspaceId:'00000000-0000-4000-8000-000000000802',sessionGeneration:'1',expiresAt:new Date(Date.now()+60_000).toISOString(),capabilities:[]};
const item={id:'00000000-0000-4000-8000-000000000803',title:'Order review',purposeContext:{purpose:'Compare saved views'},namespaces:{provider:{provider:'stripe' as const,accountId:'acct_demo',sandboxId:'sandbox_demo',livemode:false as const},application:{systemId:'orders',environmentId:'test'}},state:'ACTIVE' as const,generation:'1',createdAt:'2026-11-21T05:00:00Z',updatedAt:'2026-11-21T05:00:00Z'};
function setup(path:string,request:ReturnType<typeof vi.fn>){const client=new QueryClient({defaultOptions:{queries:{retry:false},mutations:{retry:false}}});const fetcher=request as unknown as typeof fetch;const transport=new SessionTransport(()=>client.clear(),fetcher);const api=new CaseTransport(transport,fetcher);return render(<QueryClientProvider client={client}><MemoryRouter initialEntries={[path]}><Routes><Route path="/cases" element={<PrivateRoute transport={transport}><CasesHome api={api}/></PrivateRoute>}/><Route path="/cases/new" element={<PrivateRoute transport={transport}><CreateCasePage api={api}/></PrivateRoute>}/><Route path="/cases/:caseId" element={<PrivateRoute transport={transport}><CaseDetailPage api={api}/></PrivateRoute>}/></Routes></MemoryRouter></QueryClientProvider>);}

describe('Orbit private case workflow',()=>{
  it('shows only the visible page count and exact owned context',async()=>{
    const request=vi.fn().mockResolvedValueOnce(Response.json(session)).mockResolvedValueOnce(Response.json({items:[item]}));setup('/cases',request);
    expect(await screen.findByRole('heading',{name:'Order review'})).toBeTruthy();expect(screen.getByText('1 on this page')).toBeTruthy();expect(screen.getByText('acct_demo')).toBeTruthy();expect(screen.queryByText(/total cases/i)).toBeNull();
  });
  it('supports a keyboard-native required namespace form and committed navigation',async()=>{
    const request=vi.fn().mockResolvedValueOnce(Response.json(session)).mockResolvedValueOnce(Response.json({token:'csrf',headerName:'X-CSRF-TOKEN'})).mockResolvedValueOnce(Response.json(item,{status:201})).mockResolvedValueOnce(Response.json(item));setup('/cases/new',request);
    fireEvent.change(await screen.findByLabelText('Case title Optional · 1,024 UTF-8 bytes'),{target:{value:'Order review'}});fireEvent.change(screen.getByLabelText('Stripe account ID'),{target:{value:'acct_demo'}});fireEvent.change(screen.getByLabelText('Sandbox ID'),{target:{value:'sandbox_demo'}});fireEvent.change(screen.getByLabelText('Application system ID'),{target:{value:'orders'}});fireEvent.change(screen.getByLabelText('Environment ID'),{target:{value:'test'}});fireEvent.click(screen.getByRole('button',{name:'Create private case'}));
    expect(await screen.findByRole('heading',{name:'Two declared perspectives'})).toBeTruthy();expect(screen.getByText('false')).toBeTruthy();expect(localStorage.length).toBe(0);
  });
  it('renders an owned detail with immutable namespaces and an explicit paired intake action',async()=>{
    const request=vi.fn().mockResolvedValueOnce(Response.json(session)).mockResolvedValueOnce(Response.json(item));setup('/cases/'+item.id,request);
    expect(await screen.findByText('acct_demo')).toBeTruthy();expect(screen.getByText('orders')).toBeTruthy();expect(screen.getByRole('link',{name:/Add paired evidence/}).getAttribute('href')).toBe('/cases/'+item.id+'/intakes');expect(document.querySelector('input[type=file]')).toBeNull();
  });
  it('offers sign-in without leaking a stale private list',async()=>{
    const request=vi.fn().mockResolvedValue(new Response(null,{status:401}));setup('/cases',request);expect(await screen.findByRole('heading',{name:'Sign in to continue.'})).toBeTruthy();expect(screen.queryByText('Order review')).toBeNull();
  });
});
