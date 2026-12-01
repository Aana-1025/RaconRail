import { useEffect, useRef, useState, type FormEvent } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Link, useParams } from 'react-router';
import { ApiFailure, type CaseRevision, type CaseTransport, type PatchCase } from './case-transport';
import { useSession } from './cases';
import styles from './cases.module.css';

type Draft = { title?: string; purpose?: string };
type Intent = { patch: PatchCase; etag: string; key: string };

export function CaseSettingsPage({ api }: { api: CaseTransport }) {
  const { caseId = '' } = useParams();
  const session = useSession();
  const revision = useQuery({
    queryKey: ['case-settings', session.accountId, session.workspaceId, session.sessionGeneration, caseId],
    queryFn: ({ signal }) => api.revision(caseId, signal),
    refetchOnWindowFocus: false,
  });
  return <main className={styles.page}>
    <nav className={styles.breadcrumb} aria-label="Breadcrumb">
      <Link to="/cases">Cases</Link><span aria-hidden="true">/</span><Link to={`/cases/${caseId}`}>Case</Link>
    </nav>
    <header className={styles.caseHeader}><div><h1 tabIndex={-1}>Case settings</h1></div></header>
    {revision.isPending ? <p role="status">Reading the current case revision…</p>
      : revision.isError ? <p className={styles.error} role="alert">Case settings are unavailable.</p>
      : <Settings key={caseId} api={api} initial={revision.data}/>}
  </main>;
}

function Settings({ api, initial }: { api: CaseTransport; initial: CaseRevision }) {
  const queries = useQueryClient();
  const controller = useRef<AbortController>(undefined);
  const [current, setCurrent] = useState(initial);
  const [draft, setDraft] = useState<Draft>({});
  const [working, setWorking] = useState(false);
  const [pending, setPending] = useState<Intent>();
  const [stale, setStale] = useState(false);
  const [notice, setNotice] = useState('');
  const [error, setError] = useState('');
  useEffect(() => {
    const active = new AbortController();
    controller.current = active;
    return () => active.abort();
  }, []);
  const { value, etag } = current;
  const archived = value.state === 'ARCHIVED';
  const disabled = working || stale || Boolean(pending);

  async function send(intent: Intent) {
    const signal = controller.current?.signal;
    if (!signal || signal.aborted || working) return;
    setWorking(true);
    setError('');
    setNotice('');
    try {
      const saved = await api.patch(value.id, intent.patch, intent.etag, intent.key, signal);
      setCurrent(saved);
      setPending(undefined);
      setDraft(previous => ({
        title: 'title' in intent.patch ? undefined : previous.title,
        purpose: 'purposeContext' in intent.patch ? undefined : previous.purpose,
      }));
      setNotice(`Change saved. Current case state is ${saved.value.state.toLowerCase()}.`);
      for (const key of ['cases', 'case', 'workspace-usage'])
        void queries.invalidateQueries({ queryKey: [key] });
    } catch (failure) {
      if (signal.aborted) return;
      const reason = failure instanceof ApiFailure ? failure.code : '';
      setPending(reason === 'command_pending' ? intent : undefined);
      setStale(reason === 'stale_resource');
      setError(reason === 'stale_resource' ? 'The case changed while you were editing. Load the latest revision to review your saved draft.'
        : reason === 'busy' ? 'Wait for pending evidence or analysis to finish before archiving.'
        : reason === 'quota_exceeded' ? 'This change needs more available workspace storage.'
        : reason === 'command_pending' ? 'The outcome is still unknown. Check the same change before making another.'
        : reason === 'case_not_active' ? 'Reopen the case before editing its details.'
        : 'The change could not be confirmed. Reload the case before trying again.');
    } finally {
      if (!signal.aborted) setWorking(false);
    }
  }

  async function refresh() {
    const signal = controller.current?.signal;
    if (!signal || signal.aborted || working) return;
    setWorking(true);
    try {
      setCurrent(await api.revision(value.id, signal));
      setStale(false);
      setError('');
      setNotice('Latest revision loaded. Your draft is preserved. Review the current details before saving.');
    } catch {
      if (!signal.aborted) setError('The latest revision is unavailable. Try again when the workspace is reachable.');
    } finally {
      if (!signal.aborted) setWorking(false);
    }
  }

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (disabled || archived) return;
    const patch: PatchCase = {};
    if (draft.title !== undefined) patch.title = draft.title || null;
    if (draft.purpose !== undefined) patch.purposeContext = draft.purpose ? { purpose: draft.purpose } : {};
    if (Object.keys(patch).length > 0) void send({ patch, etag, key: crypto.randomUUID() });
  }

  return <>
    <div aria-live="polite">{notice && <p role="status">{notice}</p>}</div>
    {error && <p className={styles.error} role="alert">{error}</p>}
    {stale && <button className={styles.secondary} disabled={working} onClick={() => void refresh()}>Load latest revision</button>}
    {pending && <button className={styles.secondary} disabled={working} onClick={() => void send(pending)}>Check and retry same change</button>}
    <div className={styles.detailGrid}>
      <form className={styles.formPaper} onSubmit={submit}>
        <fieldset disabled={disabled || archived}>
          <legend>Case details</legend>
          <label>Title<input value={draft.title ?? value.title ?? ''} maxLength={1024}
            onChange={event => setDraft({ ...draft, title: event.target.value })}/></label>
          <label>Purpose<textarea value={draft.purpose ?? value.purposeContext.purpose ?? ''} maxLength={1024}
            onChange={event => setDraft({ ...draft, purpose: event.target.value })}/></label>
          <button className={styles.primary} type="submit"
            disabled={draft.title === undefined && draft.purpose === undefined}>Save details</button>
        </fieldset>
        <section className={styles.namespace} aria-labelledby="fixed-case-scope">
          <h2 id="fixed-case-scope">Current saved details and source scope</h2>
          <dl className={styles.usageCounters}>
            <div><dt>Saved title</dt><dd>{value.title || 'Untitled'}</dd></div>
            <div><dt>Saved purpose</dt><dd>{value.purposeContext.purpose || 'No purpose supplied'}</dd></div>
            <div><dt>Stripe sandbox</dt><dd>{value.namespaces.provider.accountId} / {value.namespaces.provider.sandboxId}</dd></div>
            <div><dt>Application</dt><dd>{value.namespaces.application.systemId} / {value.namespaces.application.environmentId}</dd></div>
          </dl>
        </section>
      </form>
      <section className={styles.nextPanel} aria-labelledby="case-retention">
        <h2 id="case-retention">Case retention</h2>
        <p>{archived ? 'Archived · read-only' : 'Active'}</p>
        <p>Archiving keeps saved evidence and history. Reopen the case to edit, add evidence, or start analysis.</p>
        <p>Each saved change records its outcome and needs available storage.</p>
        <button type="button" className={styles.secondary} disabled={disabled}
          onClick={() => void send({ patch: { state: archived ? 'ACTIVE' : 'ARCHIVED' }, etag, key: crypto.randomUUID() })}>
          {archived ? 'Reopen case' : 'Archive case'}
        </button>
      </section>
    </div>
  </>;
}
