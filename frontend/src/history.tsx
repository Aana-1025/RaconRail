import { useEffect, useRef, useState, type ReactNode } from 'react';
import { Link, useNavigate, useParams, useSearchParams } from 'react-router';
import { useQuery } from '@tanstack/react-query';
import { ApiFailure, type CaseTransport } from './case-transport';
import { useSession } from './cases';
import type { InputTransport, InputView } from './input-transport';
import type { RunTransport, RunView } from './run-transport';
import styles from './cases.module.css';
import skin from './history.module.css';

type Services = {inputs:InputTransport; runs:RunTransport; cases:CaseTransport};
type Scope = readonly [string,string,string,string];
type Side = 'left'|'right';
type Selection = Partial<Record<Side,string>>;
const validId = (value:string) => /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(value);
const canCompare = (run:RunView|undefined) => run?.state==='PUBLISHED' && !!run.summary;
const statusLabel = (state:string) => state.replaceAll('_',' ');
const canRerun = (run:RunView) => ['PUBLISHED','FAILED','EXPIRED'].includes(run.state);

function useScope():Scope {
  const {caseId=''}=useParams();
  const {accountId,workspaceId,sessionGeneration}=useSession();
  return [accountId,workspaceId,sessionGeneration,caseId];
}

function selection(params:URLSearchParams):Selection {
  const left=params.getAll('left');
  const right=params.getAll('right');
  return {left:left.length===1&&validId(left[0])?left[0]:undefined,
    right:right.length===1&&validId(right[0])?right[0]:undefined};
}

function comparisonQuery(selected:Selection) {
  const query=new URLSearchParams();
  if(selected.left) query.set('left',selected.left);
  if(selected.right) query.set('right',selected.right);
  return query;
}

function scopedLink(path:string,query:URLSearchParams) {
  return query.size ? `${path}?${query}` : path;
}

function usePage() {
  const [pages,setPages]=useState<string[]>([]);
  return {cursor:pages.at(-1),back:()=>setPages(p=>p.slice(0,-1)),first:()=>setPages([]),
    next:(cursor:string)=>setPages(p=>[...p,cursor])};
}

function Pager({name,page,next}:{name:string;page:ReturnType<typeof usePage>;next?:string}) {
  return <nav aria-label={name} className={skin.actions}>
    <button className={styles.secondary} disabled={!page.cursor} onClick={page.back}>Previous page</button>
    <button className={styles.secondary} disabled={!page.cursor} onClick={page.first}>First page</button>
    <button className={styles.secondary} disabled={!next} onClick={()=>{if(next)page.next(next);}}>Next page</button>
  </nav>;
}

export function HistoryPage(services:Services) {
  const scope=useScope();
  return <History key={scope.join(':')} scope={scope} {...services}/>;
}

function History({scope,inputs,runs,cases}:Services&{scope:Scope}) {
  const caseId=scope[3];
  const base=`/cases/${caseId}`;
  const [params]=useSearchParams();
  const selected=selection(params);
  const rerun=params.get('rerun');
  const inputPage=usePage();
  const runPage=usePage();
  const caseQuery=useQuery({
    queryKey:['history-case',...scope],queryFn:({signal})=>cases.detail(caseId,signal),
  });
  const inputQuery=useQuery({
    queryKey:['history-inputs',...scope,inputPage.cursor],
    queryFn:({signal})=>inputs.list(caseId,10,inputPage.cursor,signal),enabled:caseQuery.isSuccess,
  });
  const runQuery=useQuery({
    queryKey:['history-runs',...scope,runPage.cursor],
    queryFn:({signal})=>runs.list(caseId,10,runPage.cursor,signal),enabled:caseQuery.isSuccess,
  });
  return <div className={styles.page}>
    <nav className={styles.breadcrumb} aria-label="Breadcrumb">
      <Link to={base}>{caseQuery.data?.title || 'Case'}</Link><span>/</span><span>History</span>
    </nav>
    <header className={skin.heading}>
      <h1 tabIndex={-1}>Input and run history</h1>
      <p>Every run points to the exact evidence version it used. Failed runs stay in this history.</p>
      {caseQuery.isSuccess && <div className={skin.actions}>
        <Link className={styles.secondary} to={scopedLink(base+'/compare',comparisonQuery(selected))}>Compare runs</Link>
        {caseQuery.data.state==='ACTIVE' && <Link className={styles.secondary} to={base+'/intakes'}>Add paired evidence</Link>}
      </div>}
    </header>
    {caseQuery.isPending && <p role="status">Opening case history…</p>}
    {caseQuery.isError && <p role="alert">This case is unavailable.</p>}
    {caseQuery.isSuccess && <>
      {rerun && validId(rerun) && caseQuery.data.state==='ACTIVE' &&
        <Rerun key={rerun} scope={scope} runId={rerun} inputs={inputs} runs={runs}/>}
      <div className={skin.history}>
        <section className={styles.paper} aria-labelledby="accepted-input-heading">
          <h2 id="accepted-input-heading">Accepted evidence</h2>
          {inputQuery.isPending && <p role="status">Loading accepted inputs…</p>}
          {inputQuery.isError && <PageError error={inputQuery.error} restart={inputPage.first} retry={()=>void inputQuery.refetch()}/>}
          {inputQuery.data && <>
            {inputQuery.data.items.length===0 && <p>No accepted evidence yet. Add a complete pair to begin.</p>}
            <ul className={skin.entries}>{inputQuery.data.items.map(input=><li key={input.id}>
              <h3><Link to={base+'/inputs/'+input.id}>Evidence version {input.ordinal}</Link></h3>
              <p>{input.versions.normalizerVersion}</p>
              <p>{input.counts.paymentIntents} payment intents · {input.counts.charges} charges · {input.counts.orders} orders</p>
              <p>Provider capture <time>{input.captureContext.providerCapturedAt}</time></p>
              <p>Application capture <time>{input.captureContext.applicationCapturedAt}</time></p>
            </li>)}</ul>
            <Pager name="Input history pages" page={inputPage} next={inputQuery.data.nextCursor}/>
          </>}
        </section>
        <section className={styles.paper} aria-labelledby="run-history-heading">
          <h2 id="run-history-heading">Analysis runs</h2>
          {runQuery.isPending && <p role="status">Loading runs…</p>}
          {runQuery.isError && <PageError error={runQuery.error} restart={runPage.first} retry={()=>void runQuery.refetch()}/>}
          {runQuery.data && <>
            {runQuery.data.items.length===0 && <p>No runs yet. Review an accepted input to start analysis.</p>}
            <ul className={skin.entries}>{runQuery.data.items.map(run=><li key={run.id} data-run-state={run.state}>
              <h3><Link to={base+'/runs/'+run.id}>{statusLabel(run.state)} · <time>{run.requestedAt}</time></Link></h3>
              <dl className={skin.facts}>
                <div><dt>Run</dt><dd><code>{run.id}</code></dd></div>
                <div><dt>Input</dt><dd><Link to={base+'/inputs/'+run.inputVersionId}><code>{run.inputVersionId}</code></Link></dd></div>
                <div><dt>Rule · currency · normalizer</dt><dd>{run.rulesVersion} · {run.currencyVersion} · {run.normalizerVersion}</dd></div>
                <div><dt>Config digest</dt><dd><code>{run.configDigest}</code></dd></div>
                <div><dt>Frozen reference</dt><dd><time>{run.referenceAt}</time></dd></div>
                <div><dt>Attempts</dt><dd>{run.attemptCount}</dd></div>
              </dl>
              <div className={skin.actions}>
                {canCompare(run) && <>
                  <Link to={base+'/runs/'+run.id+'/findings'}>Open findings</Link>
                  {(['left','right'] as const).map(side=><Link key={side}
                    to={scopedLink(base+'/compare',comparisonQuery({...selected,[side]:run.id}))}>
                    Use as {side} run
                  </Link>)}
                </>}
                {caseQuery.data.state==='ACTIVE' && canRerun(run) &&
                  <Link to={base+'/history?rerun='+run.id}>Review exact rerun</Link>}
              </div>
            </li>)}</ul>
            <Pager name="Run history pages" page={runPage} next={runQuery.data.nextCursor}/>
          </>}
        </section>
      </div>
    </>}
  </div>;
}

function PageError({error,restart,retry}:{error:unknown;restart:()=>void;retry:()=>void}) {
  const expired=error instanceof ApiFailure&&error.code==='invalid_cursor';
  return <div role="alert"><p>{expired?'This page link is no longer valid.':'This page could not be opened.'}</p>
    <button className={styles.secondary} onClick={expired?restart:retry}>{expired?'Return to first page':'Retry page'}</button>
  </div>;
}

function Rerun({scope,runId,inputs,runs}:{scope:Scope;runId:string;inputs:InputTransport;runs:RunTransport}) {
  const navigate=useNavigate();
  const caseId=scope[3];
  const base=`/cases/${caseId}`;
  const commandKey=useRef<string>(undefined);
  const active=useRef<AbortController>(undefined);
  const heading=useRef<HTMLHeadingElement>(null);
  const [busy,setBusy]=useState(false);
  const [error,setError]=useState('');
  const run=useQuery({queryKey:['rerun',...scope,runId],queryFn:({signal})=>runs.detail(caseId,runId,signal)});
  const old=run.isSuccess&&canRerun(run.data)?run.data:undefined;
  const input=useQuery({queryKey:['rerun-input',...scope,old?.inputVersionId],
    queryFn:({signal})=>inputs.detail(caseId,old!.inputVersionId,signal),enabled:!!old?.frozenConfig});
  useEffect(()=>{
    heading.current?.focus();
    return ()=>active.current?.abort();
  },[]);

  async function confirm() {
    if (!old || !input.data || active.current) return;
    const controller=new AbortController();
    active.current=controller;
    const key=commandKey.current??=crypto.randomUUID();
    setBusy(true);setError('');
    try {
      const result=await runs.rerun(caseId,input.data,old,key,controller.signal);
      if(!controller.signal.aborted) void navigate(base+'/runs/'+result.id);
    } catch(problem) {
      if(!controller.signal.aborted) setError(problem instanceof ApiFailure&&problem.code==='command_pending'
        ? 'The rerun outcome is uncertain. Retry this same request to reconcile it.'
        : 'The rerun could not be opened. Check current case access and run availability.');
    } finally {
      active.current=undefined;
      if(!controller.signal.aborted)setBusy(false);
    }
  }

  return <section className={styles.paper} aria-labelledby="exact-rerun-heading">
    <h2 tabIndex={-1} ref={heading} id="exact-rerun-heading">Review exact rerun</h2>
    {run.isPending ? <p role="status">Opening the selected run…</p> : !old?.frozenConfig || input.isError
      ? <p role="alert">This frozen run is unavailable for rerun.</p>
      : input.isPending ? <p role="status">Opening the frozen evidence…</p>
      : <>
        <p>Create a new run with evidence version {input.data.ordinal}, the same configuration, and the original reference time.</p>
        <dl className={skin.facts}>
          <div><dt>Original run</dt><dd><code>{old.id}</code></dd></div>
          <div><dt>Input</dt><dd><code>{old.inputVersionId}</code></dd></div>
          <div><dt>Config digest</dt><dd><code>{old.configDigest}</code></dd></div>
          <div><dt>Frozen reference</dt><dd><time>{old.referenceAt}</time></dd></div>
        </dl>
        <button className={styles.primary} disabled={busy} onClick={()=>void confirm()}>{busy?'Requesting rerun…':'Start exact rerun'}</button>
      </>}
    {error && <p role="alert">{error}</p>}
    <Link className={styles.secondary} to={base+'/history'}>Close rerun review</Link>
  </section>;
}

export function ComparePage({inputs,runs}:Pick<Services,'inputs'|'runs'>) {
  const scope=useScope();
  const caseId=scope[3];
  const base=`/cases/${caseId}`;
  const [params,setParams]=useSearchParams();
  const selected=selection(params);
  const duplicate=!!selected.left&&selected.left===selected.right;
  const invalid= (['left','right'] as const).some(side=>params.has(side)&&!selected[side]);
  const left=useQuery({queryKey:['compare-run',...scope,selected.left],
    queryFn:({signal})=>runs.detail(caseId,selected.left!,signal),enabled:!!selected.left&&!duplicate&&!invalid});
  const right=useQuery({queryKey:['compare-run',...scope,selected.right],
    queryFn:({signal})=>runs.detail(caseId,selected.right!,signal),enabled:!!selected.right&&!duplicate&&!invalid});
  const leftRun=left.isSuccess&&canCompare(left.data)&&left.data.id===selected.left?left.data:undefined;
  const rightRun=right.isSuccess&&canCompare(right.data)&&right.data.id===selected.right?right.data:undefined;
  const leftInput=useQuery({queryKey:['compare-input',...scope,leftRun?.inputVersionId],
    queryFn:({signal})=>inputs.detail(caseId,leftRun!.inputVersionId,signal),enabled:!!leftRun&&!!rightRun});
  const rightInput=useQuery({queryKey:['compare-input',...scope,rightRun?.inputVersionId],
    queryFn:({signal})=>inputs.detail(caseId,rightRun!.inputVersionId,signal),enabled:!!leftRun&&!!rightRun});
  const unavailable=(!!selected.left&&!left.isPending&&!leftRun)||(!!selected.right&&!right.isPending&&!rightRun);
  return <div className={styles.page}>
    <nav className={styles.breadcrumb} aria-label="Breadcrumb">
      <Link to={base}>Case</Link><span>/</span><Link to={scopedLink(base+'/history',comparisonQuery(selected))}>History</Link><span>/</span><span>Compare</span>
    </nav>
    <header className={skin.heading}><h1 tabIndex={-1}>Compare frozen runs</h1>
      <p>Choose two published runs from this case. Each column keeps its own evidence and qualified outcomes.</p>
      <div className={skin.actions}>
        <Link className={styles.secondary} to={scopedLink(base+'/history',comparisonQuery(selected))}>Choose runs in history</Link>
        <button className={styles.secondary} disabled={!leftRun||!rightRun}
          onClick={()=>setParams(comparisonQuery({left:selected.right,right:selected.left}))}>Swap sides</button>
      </div>
    </header>
    <div className={skin.history} aria-label="Selected runs">
      {(['left','right'] as const).map(side=><section className={styles.paper} key={side}>
        <h2>{side==='left'?'Left run':'Right run'}</h2>
        <p>{selected[side]?<code>{selected[side]}</code>:'Choose a published run in history.'}</p>
        {selected[side] && <button className={styles.secondary}
          onClick={()=>setParams(comparisonQuery({...selected,[side]:undefined}))}>Clear {side} run</button>}
      </section>)}
    </div>
    {invalid||duplicate ? <p role="alert">Select two distinct published runs from this case.</p>
      : unavailable||leftInput.isError||rightInput.isError
        ? <p role="alert">A selected run is unavailable for comparison. Choose another published run in history.</p>
        : selected.left&&selected.right&&(!leftRun||!rightRun||leftInput.isPending||rightInput.isPending)
          ? <p role="status">Opening the two frozen runs…</p>
          : leftRun&&rightRun&&leftInput.isSuccess&&rightInput.isSuccess&&
            leftInput.data.id===leftRun.inputVersionId&&rightInput.data.id===rightRun.inputVersionId&&
            <Comparison base={base} left={leftRun} right={rightRun} a={leftInput.data} b={rightInput.data}/>}
  </div>;
}

function Comparison({base,left,right,a,b}:{base:string;left:RunView;right:RunView;a:InputView;b:InputView}) {
  const context=(run:RunView,input:InputView)=>{
    const {provider,application}=input.namespaces;
    const capture=input.captureContext;
    return [
      ['Input version',`#${input.ordinal} · ${input.id}`],
      ['Provider scope',`${provider.provider} · ${provider.accountId} · ${provider.sandboxId}`],
      ['Application scope',`${application.systemId} · ${application.environmentId}`],
      ['Capture ID',capture.captureId],['Provider coverage',capture.providerCoverage],['Application coverage',capture.applicationCoverage],
      ['Provider capture (UTC)',capture.providerCapturedAt],['Application capture (UTC)',capture.applicationCapturedAt],
      ['Provider source version',capture.providerSourceVersion],['Application source version',capture.applicationSourceVersion],
      ['Provider exporter version',capture.providerExporterVersion],['Application exporter version',capture.applicationExporterVersion],
      ['Provider digest',input.digests.provider],['Application digest',input.digests.application],
      ['Rules',run.rulesVersion],['Currency table',run.currencyVersion],['Normalizer',run.normalizerVersion],
      ['Configuration digest',run.configDigest],['Reference time (UTC)',run.referenceAt],
      ['Grace (µs)',durationLabel(run,'graceUs')],['Freshness limit (µs)',durationLabel(run,'freshnessLimitUs')],
      ...flowLabels.map(([key,label])=>[label,declarationLabel(run,key)]),
    ];
  };
  const l=context(left,a);
  const r=context(right,b);
  const differences=l.map(([name,value],i)=>[name,value,r[i][1]] as const);
  return <>
    <section className={styles.paper}>
      <h2>Frozen context</h2>
      <p>{differences.some(([,before,after])=>before!==after)
        ?'Context differs. Read each outcome within its own evidence and configuration.'
        :'The displayed frozen context matches.'}</p>
      <ComparisonTable caption="Run and evidence context" rows={differences.map(([name,before,after])=>
        [name,<code>{before}</code>,<code>{after}</code>,before!==after])}/>
    </section>
    <section className={styles.paper}>
      <h2>Qualified outcomes</h2>
      <p>Counts describe each run independently. A lower count does not establish a repair.</p>
      <ComparisonTable caption="Independent counts by check" rows={(['state','currency','amount'] as const).map(check=>
        [check,<Counts values={left.summary!.checks[check]}/>,<Counts values={right.summary!.checks[check]}/>])}/>
      <div className={skin.history}>{([['Left',left,a],['Right',right,b]] as const).map(([side,run,input])=>
        <section key={side}>
          <h3>{side} run qualifiers</h3>
          <ul>{run.summary!.qualifiers.map(q=><li key={q}>{q.toLowerCase().replaceAll('_',' ')}</li>)}</ul>
          <div className={skin.actions}>
            <Link to={base+'/runs/'+run.id+'/findings'}>{side} findings</Link>
            <Link to={base+'/inputs/'+input.id}>{side} frozen input</Link>
          </div>
        </section>)}</div>
    </section>
  </>;
}

const flowLabels=[
  ['oneTime','One-time payment'],['fullOriginal','Full original amount'],['automaticCapture','Automatic capture'],
  ['noAdjustments','No adjustments'],['noSubscription','No subscription'],['noConnect','No Connect'],['noSplit','No split payment'],
] as const;

function declarationLabel(run:RunView, key:(typeof flowLabels)[number][0]) {
  const value=run.frozenConfig?.flowDeclarations[key];
  return value===undefined?'Unavailable':value===null?'Unknown':value?'Yes':'No';
}

function durationLabel(run:RunView, key:'graceUs'|'freshnessLimitUs') {
  if(!run.frozenConfig)return 'Unavailable';
  const value=run.frozenConfig[key];
  return value===null?'Explicit null':value??'Absent';
}

function Counts({values}:{values:NonNullable<RunView['summary']>['checks']['state']}) {
  return <ul className={skin.counts}>
    <li>Eligible {values.eligible}</li><li>Consistent {values.consistent}</li>
    <li>Discrepancy {values.discrepancy}</li><li>More evidence needed {values.moreEvidenceNeeded}</li>
    <li>Unsupported {values.unsupported}</li><li>Ambiguous {values.ambiguous}</li>
  </ul>;
}

function ComparisonTable({caption,rows}:{caption:string;rows:ReadonlyArray<readonly [string,ReactNode,ReactNode,boolean?]>}) {
  return <div className={skin.table} role="region" aria-label={caption} tabIndex={0}>
    <table><caption>{caption}</caption>
      <thead><tr><th scope="col">Field</th><th scope="col">Left run</th><th scope="col">Right run</th></tr></thead>
      <tbody>{rows.map(([name,before,after,changed])=><tr key={name} data-changed={changed||undefined}>
        <th scope="row">{name}{changed&&<span>Changed</span>}</th><td>{before}</td><td>{after}</td>
      </tr>)}</tbody>
    </table>
  </div>;
}
