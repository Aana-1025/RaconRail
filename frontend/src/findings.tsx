import { useEffect, useRef, useState, type ReactNode } from 'react';
import { Link, useLocation, useParams } from 'react-router';
import { useQuery } from '@tanstack/react-query';
import { ApiFailure, type CaseTransport } from './case-transport';
import { useSession } from './cases';
import {
  classifications, ruleIds, subjectKinds, type Finding, type FindingFilters,
  type RunSummary, type RunTransport,
} from './run-transport';
import styles from './cases.module.css';
import skin from './findings.module.css';

const label = (value: string) => value.toLowerCase().replaceAll('_', ' ');
const checkName = (rule: string) => ({'DOM-F-001':'State','DOM-F-002':'Currency','DOM-F-003':'Amount'}[rule] ?? rule);
const filters = [
  {key:'classification', name:'Classification', options:classifications, format:label},
  {key:'ruleId', name:'Check', options:ruleIds, format:checkName},
  {key:'subjectKind', name:'Subject kind', options:subjectKinds, format:label},
] as const;
const observedFields = {
  'DOM-F-001':['providerState','applicationState','elapsedLowerBoundUs','graceUs'],
  'DOM-F-002':['providerCurrency','expectedCurrency'],
  'DOM-F-003':['providerAmount','expectedAmount','providerCurrency','expectedCurrency'],
} as Record<string, string[]>;
const classificationHelp: Record<string, string> = {
  CONSISTENT: 'The saved facts agree for this check within the declared scope.',
  DISCREPANCY: 'The saved facts differ for this check. Inspect the values and their source fields.',
  MORE_EVIDENCE_NEEDED: 'One or more facts needed to assess this check are missing or inconclusive.',
  UNSUPPORTED: 'The declared flow or observed facts fall outside the supported rule scope.',
  AMBIGUOUS: 'The saved references do not establish one unambiguous binding.',
};

export function FindingsPage({runs,cases}:{runs:RunTransport;cases:CaseTransport}) {
  const {caseId='', runId='', findingId} = useParams();
  const session = useSession();
  const scope = [session.accountId, session.workspaceId, session.sessionGeneration, caseId, runId] as const;
  return <FindingsWorkspace key={scope.join(':')} runs={runs} cases={cases} scope={scope} findingId={findingId}/>;
}

function FindingsWorkspace({runs, cases, scope, findingId}:{
  runs:RunTransport; cases:CaseTransport; scope:readonly [string,string,string,string,string]; findingId?:string;
}) {
  const [, , , caseId, runId] = scope;
  const runPath = `/cases/${caseId}/runs/${runId}`;
  const findingsPath = `${runPath}/findings`;
  const [selected, setSelected] = useState<FindingFilters>({});
  const [pages, setPages] = useState<string[]>([]);
  const heading = useRef<HTMLHeadingElement>(null);
  const findingListHeading = useRef<HTMLHeadingElement>(null);
  const cursor = pages.at(-1);
  const status = useQuery({
    queryKey:['published-run', ...scope],
    queryFn:({signal}) => runs.detail(caseId, runId, signal),
  });
  const published = status.data?.state === 'PUBLISHED' && !!status.data.summary && !status.isError;
  useEffect(() => { if (published && !findingId) heading.current?.focus(); },[published,findingId]);
  const caseContext = useQuery({
    queryKey:['findings-case', ...scope.slice(0,4)],
    queryFn:({signal}) => cases.detail(caseId, signal),
    enabled:published,
  });
  const page = useQuery({
    queryKey:['findings', ...scope, selected, cursor],
    queryFn:({signal}) => runs.findings(caseId, runId, selected, cursor, signal),
    enabled:published,
  });
  const detail = useQuery({
    queryKey:['finding', ...scope, findingId],
    queryFn:({signal}) => runs.finding(caseId, runId, findingId!, signal),
    enabled:published && !!findingId,
  });
  const changeFilter = (key:keyof FindingFilters, value:string) => {
    setSelected(current => ({...current, [key]:value || undefined}));
    setPages([]);
  };

  if (status.isPending) return <div className={styles.page}><p role="status">Checking publication…</p></div>;
  if (!published) return <div className={styles.page}>
    <h1 tabIndex={-1}>Findings unavailable</h1>
    <p role="status">{status.isError ? 'This run could not be opened.' : 'This run has no published findings.'}</p>
    <Link className={styles.secondary} to={runPath}>Open run status</Link>
  </div>;
  const run = status.data!;
  const summary = run.summary!;
  const canGoBack = page.isSuccess && pages.length > 0;
  const nextCursor = page.isSuccess ? page.data.nextCursor : undefined;

  return <div className={styles.page}>
    <nav className={styles.breadcrumb} aria-label="Breadcrumb">
      <Link to={`/cases/${caseId}`}>{caseContext.data?.title || 'Case'}</Link><span>/</span>
      <Link to={runPath}>Run</Link><span>/</span><span>Findings</span>
    </nav>
    <header className={skin.hero}>
      <p className={styles.eyebrow}>Published comparison</p>
      <h1 ref={heading} tabIndex={-1}>Evidence-backed findings</h1>
      <dl className={skin.context}>
        <Fact name="Run" value={runId}/><Fact name="Frozen input" value={run.inputVersionId}/>
        <Fact name="Rule version" value={run.rulesVersion}/><Fact name="Reference time" value={run.referenceAt}/>
      </dl>
    </header>
    <CheckSummary summary={summary}/>
    <div className={skin.workspace}>
      <section className={styles.paper} aria-labelledby="finding-list-title">
        <h2 id="finding-list-title" ref={findingListHeading} tabIndex={-1}>Findings</h2>
        <div className={skin.filters}>
          {filters.map(({key,name,options,format}) => <label key={key}>{name}
            <select value={selected[key] ?? ''} onChange={event => changeFilter(key,event.target.value)}>
              <option value="">All</option>
              {options.map(option => <option key={option} value={option}>{format(option)}</option>)}
            </select>
          </label>)}
        </div>
        {page.isPending ? <p role="status">Opening findings…</p> : page.isError ?
          <div role="alert">
            <p>{page.error instanceof ApiFailure && page.error.code === 'invalid_cursor'
              ? 'This page link expired. Return to the first page.' : 'This page could not be opened.'}</p>
            <button className={styles.secondary} onClick={() => {
              findingListHeading.current?.focus();
              if (cursor) setPages([]);
              else void page.refetch();
            }}>
              {cursor ? 'First page' : 'Retry findings'}
            </button>
          </div> : <>
            <p aria-live="polite">{page.data.items.length === 0
              ? 'No findings match this page and its filters.' : `${page.data.items.length} on this page`}</p>
            <ul className={skin.list}>
              {page.data.items.map(item => <li key={item.id}>
                <Link to={`${findingsPath}/${item.id}`} aria-current={findingId === item.id ? 'page' : undefined}>
                  <strong>{checkName(item.ruleId)} · {label(item.classification)}</strong>
                  <span>{label(item.subjectKind)} · <code>{item.subjectId}</code></span>
                </Link>
              </li>)}
            </ul>
          </>}
        <nav aria-label="Finding pages" className={skin.paging}>
          <button className={styles.secondary} aria-disabled={!canGoBack} tabIndex={canGoBack ? undefined : -1}
            onClick={() => { if (canGoBack) setPages(p => p.slice(0,-1)); }}>Previous page</button>
          <button className={styles.secondary} aria-disabled={!nextCursor} tabIndex={nextCursor ? undefined : -1}
            onClick={() => { if (nextCursor) setPages(p => [...p,nextCursor]); }}>Next page</button>
        </nav>
      </section>
      {findingId && (detail.isPending ? <p role="status">Opening evidence…</p> : detail.isError ?
        <section className={styles.paper}><h2>Finding unavailable</h2><p role="alert">This finding could not be opened.</p>
          <Link to={findingsPath}>Return to findings</Link></section> :
        <FindingDetail finding={detail.data} listPath={findingsPath}/>)}
    </div>
  </div>;
}

function CheckSummary({summary}:{summary:RunSummary}) {
  return <section className={styles.paper} aria-labelledby="check-summary-title">
    <h2 id="check-summary-title">Independent checks</h2>
    <p>{summary.findingCount} findings in this published run</p>
    <div className={skin.table} tabIndex={0} role="region" aria-label="Comparison counts">
      <table><caption>Frozen counts by check</caption><thead><tr>
        {['Check','Eligible','Consistent','Discrepancy','More evidence needed','Unsupported','Ambiguous']
          .map(name => <th key={name} scope="col">{name}</th>)}
      </tr></thead><tbody>
        {(['state','currency','amount'] as const).map(name => {
          const count = summary.checks[name];
          return <tr key={name}><th scope="row">{name}</th>
            {[count.eligible,count.consistent,count.discrepancy,count.moreEvidenceNeeded,count.unsupported,count.ambiguous]
              .map((value,index) => <td key={index}>{value}</td>)}
          </tr>;
        })}
      </tbody></table>
    </div>
    {Object.values(summary.checks).every(count => count.eligible === '0') &&
      <p>No checks were eligible for a consistent or discrepant finding.</p>}
  </section>;
}

function Fact({name,value,missing='Absent'}:{name:string;value:unknown;missing?:string}) {
  let display: ReactNode = <em>{missing}</em>;
  if (value === null) display = <em>Explicit null</em>;
  if (typeof value === 'string' || typeof value === 'boolean') display = <code>{String(value)}</code>;
  return <div><dt>{name}</dt><dd>{display}</dd></div>;
}

function FindingDetail({finding, listPath}:{finding:Finding;listPath:string}) {
  const {hash} = useLocation();
  const heading = useRef<HTMLHeadingElement>(null);
  const observations = useRef<HTMLHeadingElement>(null);
  useEffect(() => {
    (hash === '#observations' ? observations.current : heading.current)?.focus();
  },[finding.id,hash]);
  const {ruleContext:context} = finding;
  const values = [...new Set([...(observedFields[finding.ruleId] ?? []), ...Object.keys(finding.observedValues)])];
  return <article className={styles.paper} aria-labelledby="finding-detail-title">
    <Link className={styles.secondary} to={listPath}>Return to findings</Link>
    <h2 id="finding-detail-title" ref={heading} tabIndex={-1}>{checkName(finding.ruleId)} · {label(finding.classification)}</h2>
    <p><code>{finding.subjectId}</code> · {label(finding.subjectKind)}</p>
    <p>{classificationHelp[finding.classification] ?? 'This rule returned an unrecognized classification.'}</p>
    <p>Reason: <code>{finding.explanationCode}</code></p>
    <h3>Observed values</h3>
    <dl className={skin.context}>{values.map(name => <Fact key={name} name={name} value={finding.observedValues[name]}/>)}</dl>
    <h3>Source fields</h3>
    <p>Record indices are zero-based within each saved artifact.</p>
    {finding.sourceRefs.map(ref => {
      const source = finding.sourceRecords.find(({source}) =>
        source.artifactRole === ref.artifactRole && source.recordIndex === ref.recordIndex);
      const field = ref.fieldPointer.slice(1);
      return <details key={`${ref.artifactRole}:${ref.recordIndex}:${ref.fieldPointer}`} className={skin.source}>
        <summary>{ref.artifactRole} · record {ref.recordIndex} · <code>{ref.fieldPointer}</code></summary>
        {source ? <dl className={skin.context}>
          <Fact name="Record ID" value={source.record.id}/>
          {field === 'observation' ? ['readStart','readEnd','clockErrorUs'].map(name =>
            <Fact key={name} name={name} missing="Unknown"
              value={source.record.observation[name as keyof typeof source.record.observation]}/>)
            : <Fact name={field} value={source.record[field]}/>}
        </dl> : <p>Referenced normalized record is unavailable.</p>}
      </details>;
    })}
    <h3 id="observations" ref={observations} tabIndex={-1}>Independent observations</h3>
    <p>Read windows describe the saved observations. Clock error bounds qualify any elapsed-time comparison.</p>
    {finding.sourceRecords.map(({record,source}) => <section className={skin.window}
      key={`${source.artifactRole}:${source.recordIndex}`}>
      <h4>{source.artifactRole} · <code>{record.id}</code></h4>
      <dl className={skin.context}>
        <Fact name="Read start (UTC)" missing="Unknown" value={record.observation.readStart}/>
        <Fact name="Read end (UTC)" missing="Unknown" value={record.observation.readEnd}/>
        <Fact name="Clock error (µs)" missing="Unknown" value={record.observation.clockErrorUs}/>
      </dl>
    </section>)}
    <dl className={skin.context}>
      <Fact name="Conservative elapsed lower bound (µs)" value={finding.observedValues.elapsedLowerBoundUs}/>
      <Fact name="Declared grace (µs)" value={context.config.graceUs}/>
      <Fact name="Declared freshness limit (µs)" value={context.config.freshnessLimitUs}/>
      <Fact name="Frozen reference (UTC)" value={context.referenceAt}/>
    </dl>
    <h3>Rule and limitations</h3>
    <dl className={skin.context}>
      <Fact name="Rule ID" value={finding.ruleId}/><Fact name="Rules version" value={context.rulesVersion}/>
      <Fact name="Currency version" value={context.currencyVersion}/>
      <Fact name="Normalizer" value={context.normalizerVersion}/><Fact name="Configuration digest" value={context.configDigest}/>
      <Fact name="Frozen input" value={context.inputVersionId}/>
    </dl>
    <details><summary>Declared flow</summary><dl className={skin.context}>
      {Object.entries(context.config.flowDeclarations).map(([name,value]) =>
        <Fact key={name} name={name} value={value === null ? 'Unknown' : value}/>)}
    </dl></details>
    <ul className={skin.qualifiers}>{finding.qualifiers.map(value => <li key={value}>{label(value)}</li>)}</ul>
  </article>;
}
