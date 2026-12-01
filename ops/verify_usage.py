"""Verify case lifecycle and logical workspace usage with local PostgreSQL, OIDC and Chromium."""
import os
from pathlib import Path
import subprocess
import sys
from datetime import datetime

import requests

from verify_findings import verify_chromium


def verify_usage(root, env, temp, evidence, origin, owner, neighbor, check):
    path = origin + '/api/v1/workspace/usage'
    anonymous = requests.get(path, timeout=5)
    check('anonymous usage returns safe no-store authentication failure',
          anonymous.status_code == 401 and anonymous.json()['code'] == 'unauthenticated'
          and 'no-store' in anonymous.headers.get('Cache-Control', ''))
    supplied_scope = neighbor.get(path, params={'workspaceId': owner.get(origin + '/api/session', timeout=5).json()['workspaceId']},
                                  timeout=5)
    check('usage rejects client-selected workspace scope', supplied_scope.status_code == 400)
    response = owner.get(path, timeout=5)
    check('owner usage is private and uncached', response.status_code == 200
          and 'no-store' in response.headers.get('Cache-Control', ''))
    data = response.json()
    counters = ['quotaBytes', 'usedBytes', 'reservedBytes', 'availableBytes']
    check('usage counters are exact canonical decimal strings',
          all(isinstance(data[key], str) and str(int(data[key])) == data[key] for key in counters)
          and data['quotaBytes'] == '524288000' and int(data['usedBytes']) > 0
          and int(data['availableBytes']) == max(0, int(data['quotaBytes']) - int(data['usedBytes']) - int(data['reservedBytes'])))
    check('usage reports its codec and UTC observation time',
          data['accountingVersion'] == 'AccountingCodecV1' and data['observedAt'].endswith('Z')
          and datetime.fromisoformat(data['observedAt']).utcoffset().total_seconds() == 0)
    other = neighbor.get(path, timeout=5)
    check('second authenticated owner sees only its empty workspace',
          other.status_code == 200 and other.json()['usedBytes'] == '0')

    cookie = next(cookie for cookie in owner.cookies if cookie.name == 'rr_dev_session')
    payload = {'origin': origin, 'cookie': cookie.value, 'profile': str(temp / 'usage-browser-profile'),
               'usage': {'usedBytes': data['usedBytes'], 'availableBytes': data['availableBytes']}}
    verify_chromium(root, env, evidence, 'usage-browser.json', payload, check)


def verify_case_settings(root, env, temp, evidence, origin, case_id, run_id, descriptor, run, owner, neighbor,
                         check, run_body, run_headers, upload):
    base = origin + '/api/v1/cases/' + case_id
    path = origin + '/api/v1/workspace/usage'
    initial = owner.get(base, timeout=5)
    first = initial.headers['ETag']
    csrf = owner.get(origin + '/api/csrf', timeout=5).json()['token']

    def patch(key, body, etag=None, session=owner, token=csrf):
        headers = {'Origin': origin, 'Command-Key': key}
        if etag is not None:
            headers['If-Match'] = etag
        if token is not None:
            headers['X-CSRF-TOKEN'] = token
        return session.patch(base, headers=headers, json=body, timeout=5)

    edit = {'title': 'Updated case', 'purposeContext': {}}
    check('missing CSRF denies a case PATCH', patch('rr15_patch_csrf_01', edit, first, token=None).status_code == 403)
    denied = patch('rr15_patch_other_1', edit, session=neighbor, token=neighbor.get(origin + '/api/csrf', timeout=5).json()['token'])
    check('foreign case scope is denied before ETag disclosure', denied.status_code == 404)
    precondition = patch('rr15_patch_no_tag1', edit)
    check('owned edit requires a validator', precondition.status_code == 428 and precondition.json()['code'] == 'precondition_required')
    for index, invalid in enumerate(['*', 'W/' + first, first + ', ' + first]):
        check('rejects non-single strong validator form ' + str(index),
              patch('rr15_patch_bad_tag' + str(index), edit, invalid).status_code == 400)
    check('namespaces cannot be patched',
          patch('rr15_patch_scope_1', {'providerNamespace': {'accountId': 'foreign'}}, first).status_code == 422)
    changed = patch('rr15_patch_edit_01', edit, first)
    check('conditional metadata update replaces purpose and advances only revision',
          changed.status_code == 200 and changed.json()['title'] == edit['title']
          and changed.json()['purposeContext'] == {}
          and changed.json()['namespaces'] == initial.json()['namespaces']
          and changed.json()['generation'] == initial.json()['generation'] and changed.headers['ETag'] != first)
    stale = patch('rr15_patch_stale_1', {'title': 'Stale draft'}, first)
    check('old validator cannot overwrite an intervening update', stale.status_code == 412 and stale.json()['code'] == 'stale_resource')
    effect = {'state': 'COMMITTED', 'effectKind': 'CASE', 'effectId': case_id}
    check('lost PATCH acknowledgment is recoverable with the original key and revision',
          patch('rr15_patch_edit_01', edit, first).json() == effect
          and owner.get(origin + '/api/v1/commands/PATCH_CASE/rr15_patch_edit_01', timeout=5).json() == effect)
    check('changed intent under the original key conflicts before stale handling',
          patch('rr15_patch_edit_01', {'title': 'Changed retry'}, first).status_code == 409)

    used = int(owner.get(path, timeout=5).json()['usedBytes'])
    archived = patch('rr15_patch_archive', {'state': 'ARCHIVED'}, changed.headers['ETag'])
    check('idle archive keeps history and charges its exact case-state and command delta',
          archived.status_code == 200 and archived.json()['state'] == 'ARCHIVED'
          and int(owner.get(path, timeout=5).json()['usedBytes']) == used + patch_effect_size('rr15_patch_archive') + 2
          and owner.get(base + '/runs/' + run_id, timeout=5).json() == run
          and owner.get(base + '/inputs/' + descriptor['id'], timeout=5).json() == descriptor)
    check('archived case leaves default list and enters private archived list',
          case_id not in [item['id'] for item in owner.get(origin + '/api/v1/cases', timeout=5).json()['items']]
          and case_id in [item['id'] for item in owner.get(origin + '/api/v1/cases', params={'state': 'ARCHIVED'}, timeout=5).json()['items']])
    denied = patch('rr15_patch_arch_edit', edit, archived.headers['ETag'])
    check('archived case is read-only', denied.status_code == 409 and denied.json()['code'] == 'case_not_active')
    same_state = patch('rr15_patch_arch_repeat', {'state': 'ARCHIVED'}, archived.headers['ETag'])
    check('new archive key cannot alter an already archived case',
          same_state.status_code == 409 and owner.get(base, timeout=5).headers['ETag'] == archived.headers['ETag'])
    check('archived case cannot admit a new intake or analysis',
          upload('rr15_intake_archived').status_code in (404, 409)
          and owner.post(base + '/runs', json=run_body, headers={**run_headers, 'Command-Key': 'rr15_run_archived_1'}, timeout=5).status_code in (404, 409))
    reopened = patch('rr15_patch_reopen1', {'state': 'ACTIVE'}, archived.headers['ETag'])
    check('reopen restores active case without changing generation or frozen run',
          reopened.status_code == 200 and reopened.json()['state'] == 'ACTIVE'
          and reopened.json()['generation'] == archived.json()['generation']
          and owner.get(base + '/runs/' + run_id, timeout=5).json() == run
          and int(owner.get(path, timeout=5).json()['usedBytes']) == used + patch_effect_size('rr15_patch_archive') + patch_effect_size('rr15_patch_reopen1'))
    cookie = next(cookie for cookie in owner.cookies if cookie.name == 'rr_dev_session')
    payload = {'origin': origin, 'cookie': cookie.value, 'profile': str(temp / 'settings-browser-profile'),
               'settings': {'casePath': '/cases/' + case_id}}
    verify_chromium(root, env, evidence, 'settings-browser.json', payload, check)


def start_with_usage_checks(env, origin, base, owner, request_body, run_headers, run, check):
    container = env['RR_TEST_DB_CONTAINER']
    label = run(['docker', 'inspect', container, '--format', '{{ index .Config.Labels "dev.reconrail.test" }}'])
    if label != container:
        raise RuntimeError('Assertion failed: queued-run fixture owns the disposable database')

    def sql(statement):
        return run(['docker', 'exec', '-i', container, 'psql', '-X', '-tA', '-v', 'ON_ERROR_STOP=1',
                    '-U', 'postgres', '-d', 'reconrail', '-c', statement])

    path = origin + '/api/v1/workspace/usage'
    before = owner.get(path, timeout=5).json()
    tag = owner.get(base, timeout=5).headers['ETag']
    # Hold the real scheduler row from its first atomic insert. The HTTP server,
    # reservation path, and archive guard run as their ordinary nonowner roles.
    sql("""
        CREATE FUNCTION rr_internal.usage_fixture_delay() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN NEW.execution_time := CURRENT_TIMESTAMP + interval '5 minutes'; RETURN NEW; END;
        $$;
        CREATE TRIGGER usage_fixture_delay BEFORE INSERT ON rr_internal.scheduled_tasks
        FOR EACH ROW WHEN (NEW.task_name = 'rr-analysis-run-v1')
        EXECUTE FUNCTION rr_internal.usage_fixture_delay();
    """)
    try:
        started = owner.post(base + '/runs', json=request_body, headers=run_headers, timeout=10)
        check('analysis reservation is committed before testing archive denial', started.status_code == 202)
        reserved = owner.get(path, timeout=5).json()
        reservation = 64 * 1024 * 1024
        check('usage reflects the real 64 MiB run reservation in one snapshot',
              reserved['usedBytes'] == before['usedBytes']
              and int(reserved['reservedBytes']) == int(before['reservedBytes']) + reservation
              and int(reserved['availableBytes']) == int(before['availableBytes']) - reservation)
        archive = owner.patch(base, json={'state': 'ARCHIVED'}, timeout=5, headers={
            **run_headers, 'If-Match': tag, 'Command-Key': 'rr15_queued_archive_1',
        })
        check('queued analysis blocks archive without changing revision or accounting',
              archive.status_code == 409 and archive.json()['code'] == 'busy'
              and owner.get(base, timeout=5).headers['ETag'] == tag
              and owner.get(path, timeout=5).json()['reservedBytes'] == reserved['reservedBytes'])
        return started
    finally:
        sql("""
            DROP TRIGGER usage_fixture_delay ON rr_internal.scheduled_tasks;
            DROP FUNCTION rr_internal.usage_fixture_delay();
            UPDATE rr_internal.scheduled_tasks SET execution_time=CURRENT_TIMESTAMP
            WHERE task_name='rr-analysis-run-v1' AND execution_time>CURRENT_TIMESTAMP AND NOT picked;
        """)


def patch_effect_size(key):
    # Independent byte count for the approved command row layout.
    account, generation, effect, timestamp = 17, 9, 17, 9
    text = sum(5 + len(value.encode()) for value in ('PATCH_CASE', key, 'FingerprintV1', 'CASE', 'UPDATED'))
    return 128 + account + generation + effect + timestamp + text + 5 + 32


if __name__ == '__main__':
    env = os.environ.copy()
    env.update(dict.fromkeys(('RR_ACCESS_TESTS', 'RR_OIDC_TESTS', 'RR_SECURITY_ONLY',
                              'RR_CASE_TESTS', 'RR_INTAKE_TESTS', 'RR_RUN_TESTS',
                              'RR_CASE_FLOW', 'RR_INTAKE_FLOW', 'RR_INPUT_FLOW', 'RR_RUN_FLOW',
                              'RR_OUTPUT_FLOW', 'RR_USAGE_FLOW'), '1'))
    sys.exit(subprocess.run([sys.executable, str(Path(__file__).with_name('verify_pg.py'))], env=env).returncode)
