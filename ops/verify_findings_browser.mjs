// Chromium integration test for the disposable local OIDC and findings fixture.
import { spawn } from 'node:child_process';
import { readFile, access, writeFile } from 'node:fs/promises';
import { once } from 'node:events';
import { join } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { verifyHistory } from './verify_history_browser.mjs';
import { verifyOrbit } from './verify_orbit_browser.mjs';

const chunks = [];
for await (const chunk of process.stdin) chunks.push(chunk);
const fixture = JSON.parse(Buffer.concat(chunks).toString('utf8'));
const origin = new URL(fixture.origin);
if (origin.protocol !== 'http:' || origin.hostname !== '127.0.0.1' || !origin.port) {
  throw new Error('Browser fixture requires an isolated loopback origin');
}
const candidates = process.platform === 'win32'
  ? [join(process.env['ProgramFiles(x86)'] ?? 'C:/Program Files (x86)', 'Microsoft/Edge/Application/msedge.exe'),
     join(process.env.ProgramFiles ?? 'C:/Program Files', 'Google/Chrome/Application/chrome.exe')]
  : ['/usr/bin/chromium', '/usr/bin/google-chrome'];
const executable = (await Promise.all(candidates.map(async path => {
  try { await access(path); return path; } catch { return undefined; }
}))).find(Boolean);
if (!executable) {
  console.error('Installed Chromium browser unavailable');
  process.exit(2);
}
const browser = spawn(executable, [
  '--headless', '--no-first-run', '--disable-background-networking', '--no-default-browser-check',
  '--remote-debugging-port=0', '--remote-debugging-address=127.0.0.1', `--user-data-dir=${fixture.profile}`,
  '--window-size=1360,900', 'about:blank',
], { stdio:'ignore', windowsHide:true });
let socket;
let closeBrowser;
const passes = [];
const stopped = once(browser, 'exit');
stopped.catch(() => {});
let stage = 'starting the isolated Chromium profile';
async function until(predicate) {
  for (let attempt = 0; attempt < 160; attempt++) {
    const result = await predicate();
    if (result) return result;
    await delay(75);
  }
  throw new Error('Browser assertion timed out');
}

try {
  const port = await until(async () => {
    try {
      const raw = await readFile(join(fixture.profile, 'DevToolsActivePort'), 'utf8');
      return raw.match(/^([1-9][0-9]{0,4})\r?\n/)?.[1];
    } catch (error) {
      if (error.code !== 'ENOENT') throw error;
    }
  });
  const targets = await (await fetch(`http://127.0.0.1:${port}/json/list`)).json();
  const target = targets.find(page => page.type === 'page');
  const endpoint = new URL(target.webSocketDebuggerUrl);
  if (endpoint.hostname !== '127.0.0.1' || endpoint.port !== port) throw new Error('Unexpected browser endpoint');
  socket = new WebSocket(endpoint);
  await once(socket, 'open', {signal: AbortSignal.timeout(7000)});
  let id = 0;
  const requests = new Map();
  socket.addEventListener('message', ({data}) => {
    const message = JSON.parse(data);
    requests.get(message.id)?.(message);
  });
  function command(method, params) {
    const request = ++id;
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => { requests.delete(request); reject(new Error('Browser command timed out')); }, 8000);
      requests.set(request, message => {
        clearTimeout(timer);
        requests.delete(request);
        if (message.error) reject(new Error('Browser command failed: '+method));
        else resolve(message.result);
      });
      socket.send(JSON.stringify({id:request,method,params}));
    });
  }
  closeBrowser = () => command('Browser.close');
  async function evaluate(expression) {
    const result = await command('Runtime.evaluate', {expression, returnByValue:true, awaitPromise:true});
    if (result.exceptionDetails) throw new Error('Browser assertion script failed');
    return result.result.value;
  }
  async function check(name, expression) {
    stage = name;
    await until(() => evaluate(expression));
    passes.push(name);
  }
  const click = selector => evaluate(`document.querySelector(${JSON.stringify(selector)})?.click()`);
  const open = path => command('Page.navigate', {url:origin.origin+path});
  const amount = fixture.path+'/'+fixture.amountId;
  const state = fixture.path+'/'+fixture.stateId+'#observations';
  const detail = 'article[aria-labelledby="finding-detail-title"]';
  if (!fixture.orbit) {
    const cookie = await command('Network.setCookie', {
      name:'rr_dev_session', value:fixture.cookie, url:origin.origin+'/', path:'/', httpOnly:true, sameSite:'Lax',
    });
    if (!cookie.success) throw new Error('Browser fixture cookie was unavailable');
  }
  if (fixture.orbit) {
    const saveScreenshot = async width => {
      const { data } = await command('Page.captureScreenshot', { format:'png' });
      await writeFile(join(fixture.screenshots, `orbit-${width}.png`), Buffer.from(data, 'base64'));
    };
    await verifyOrbit({ open, check, evaluate, command, saveScreenshot });
  } else if (fixture.protectedClosure) {
    const identity = fixture.protectedClosure;
    await open('/account');
    await check('protected Chromium requires an explicit fresh sign-in intent',
      "document.querySelector('[aria-labelledby=close-account] form button')?.disabled === true");
    await click('[aria-labelledby=close-account] input[type=checkbox]');
    await click('[aria-labelledby=close-account] form button');
    await check('protected Chromium receives the actual Keycloak sign-in form',
      `location.origin === ${JSON.stringify(new URL(identity.issuer).origin)} && !!document.querySelector('#kc-form-login')`);
    await evaluate(`(() => {
      document.querySelector('#username').value = ${JSON.stringify(identity.user)};
      document.querySelector('#password').value = ${JSON.stringify(identity.password)};
    })()`);
    await click('#kc-login');
    await check('fresh Keycloak sign-in returns to final closure confirmation',
      `location.origin === ${JSON.stringify(origin.origin)} && location.pathname === '/account'
        && document.querySelector('[aria-labelledby=close-account] form button')?.textContent === 'Permanently close account'
        && document.querySelector('[aria-labelledby=close-account] form button').disabled`);
    await click('[aria-labelledby=close-account] input[type=checkbox]');
    await click('[aria-labelledby=close-account] form button');
    await check('protected Chromium receives the once-only receipt after account closure',
      `location.pathname === '/closure-status' && !location.search && !location.hash
        && document.querySelector('#closure-receipt')?.value.length === 43
        && document.body.textContent.includes('Closure accepted.')`);
    await command('Network.clearBrowserCookies');
    await click('form button');
    await check('protected Chromium uses the receipt without any authenticated session',
      "['Access revoked','Removing saved data','Active data removed','Finishing account retirement','Account retired'].includes(document.querySelector('[role=status] strong')?.textContent)");
    await command('Page.reload');
    await check('receipt is cleared when Chromium reloads the status screen',
      "document.querySelector('#closure-receipt')?.value === '' && document.querySelector('form button')?.disabled === true");
  } else if (fixture.closure) {
    await open('/account');
    await check('Chromium hides closure controls when trusted infrastructure is unavailable',
      "document.querySelector('h1')?.textContent === 'Workspace usage' && !document.querySelector('#close-account')");
    await command('Network.clearBrowserCookies');
    await open('/closure-status');
    await check('Chromium opens the receipt form without a current session',
      "document.querySelector('h1')?.textContent === 'Account closure status' && !!document.querySelector('#closure-receipt')");
    await evaluate(`(() => {
      const field = document.querySelector('#closure-receipt');
      Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set.call(field, 'A'.repeat(43));
      field.dispatchEvent(new Event('input', { bubbles: true }));
    })()`);
    await check('Chromium accepts a receipt only through the explicit status action',
      "document.querySelector('#closure-receipt').value.length === 43 && !document.querySelector('form button').disabled");
    await click('form button');
    await check('Chromium shows the generic unavailable receipt message and keeps it out of the URL',
      "document.querySelector('[role=alert]')?.textContent === 'This receipt is invalid or has expired.' && !location.search && !location.hash");
  } else if (fixture.usage) {
    await open('/cases');
    await check('Chromium shows the private Workspace usage entry', "!!document.querySelector('a[href=\"/account\"]')");
    await click('a[href="/account"]');
    const expected = JSON.stringify(fixture.usage);
    await check('Chromium displays exact owned counters with an observation timestamp', `(() => {
      const fields = [...document.querySelectorAll('dd')].map(field => field.textContent);
      const expected = ${expected};
      return document.querySelector('h1')?.textContent === 'Workspace usage'
        && !!document.querySelector('time[datetime]')
        && fields.includes(BigInt(expected.usedBytes).toLocaleString() + ' bytes')
        && fields.includes(BigInt(expected.availableBytes).toLocaleString() + ' bytes');
    })()`);
    await command('Emulation.setDeviceMetricsOverride',{width:390,height:844,deviceScaleFactor:1,mobile:false});
    await check('Chromium compact usage fits without horizontal overflow',
      'innerWidth === 390 && document.documentElement.scrollWidth <= innerWidth');
    await evaluate(`(() => {
      const request = window.fetch.bind(window);
      window.fetch = (input, options) => input === '/api/v1/workspace/usage'
        ? Promise.resolve(new Response(null, {status:503})) : request(input, options);
      document.querySelector('button') && [...document.querySelectorAll('button')]
        .find(button => button.textContent === 'Refresh usage')?.click();
    })()`);
    await check('Chromium refresh failure removes stale numbers and shows unavailable',
      "document.querySelector('[role=alert]')?.textContent.includes('Workspace usage is unavailable') && !document.querySelector('dd')");
  } else if (fixture.settings) {
    const casePath = fixture.settings.casePath;
    const settings = casePath + '/settings';
    const press = label => evaluate(`[...document.querySelectorAll('button')].find(button => button.textContent === ${JSON.stringify(label)})?.click()`);
    await open(casePath);
    await check('Chromium opens the owned case settings entry',
      `!!document.querySelector(${JSON.stringify('a[href="' + settings + '"]')})`);
    await click('a[href="' + settings + '"]');
    await check('Chromium loads current metadata before enabling case settings',
      "document.querySelector('h1')?.textContent === 'Case settings' && document.querySelector('input')?.value === 'Updated case'");
    await evaluate(`(() => {
      const field = document.querySelector('input');
      Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set.call(field, 'My browser draft');
      field.dispatchEvent(new Event('input', {bubbles:true}));
    })()`);
    const changed = await evaluate(`(async () => {
      const path = ${JSON.stringify('/api/v1' + casePath)};
      const rev = await fetch(path, {cache:'no-store'});
      const csrf = await fetch('/api/csrf').then(response => response.json());
      const edit = await fetch(path, {method:'PATCH', headers:{
        'Content-Type':'application/json', 'If-Match':rev.headers.get('ETag'),
        'Command-Key':'rr15_browser_other_01', [csrf.headerName]:csrf.token
      }, body:JSON.stringify({title:'Other saved title'})});
      return edit.status;
    })()`);
    if (changed !== 200) throw new Error('Could not stage concurrent edit');
    await press('Save details');
    await check('Chromium exposes revision conflict and preserves the edited draft',
      "document.querySelector('[role=alert]')?.textContent.includes('case changed') && document.querySelector('input')?.value === 'My browser draft'");
    await press('Load latest revision');
    await check('Chromium lets the owner review new saved metadata alongside the draft',
      "document.body.innerText.includes('Other saved title') && document.querySelector('input')?.value === 'My browser draft'");
    await press('Save details');
    await check('Chromium saves the reviewed draft with the new revision',
      "document.querySelector('[role=status]')?.textContent.includes('Change saved') && document.body.innerText.includes('My browser draft')");
    await press('Archive case');
    await check('Chromium archive shows authoritative read-only controls',
      "document.body.innerText.includes('Archived · read-only') && document.querySelector('input')?.matches(':disabled')");
    await press('Reopen case');
    await check('Chromium reopen restores metadata editing',
      "document.querySelector('[role=status]')?.textContent.includes('state is active') && !document.querySelector('input')?.matches(':disabled')");
  } else if (fixture.history) {
    await verifyHistory(fixture.history,{open,check,click,evaluate,command});
  } else {
  await open(fixture.path.replace(/\/findings$/, ''));
  await check('Chromium opens the published run from its durable URL', "document.querySelector('h1')?.textContent === 'PUBLISHED'");
  await click(`a[href="${fixture.path}"]`);
  await check('Chromium follows the findings action and shows independent counts',
    "document.querySelector('table caption')?.textContent === 'Frozen counts by check' && document.querySelectorAll('tbody tr').length === 3");
  await check('Chromium renders the bounded three-item fixture page',
    `document.querySelectorAll('a[href^="${fixture.path}/"]').length === 3`);
  await click(`a[href="${amount}"]`);
  await check('Chromium opens the exact amount detail',
    `document.querySelector('${detail}')?.textContent.includes(${JSON.stringify(fixture.expectedAmount)})`);
  await evaluate(`[...document.querySelectorAll('${detail} summary')].find(e => e.textContent.includes('/expectedAmount'))?.click()`);
  await check('Chromium reveals the exact normalized source field',
    `[...document.querySelectorAll('${detail} details[open] dd')].some(e=>e.textContent===${JSON.stringify(fixture.expectedAmount)})`);
  await command('Page.reload');
  await check('Chromium reload retains the same finding and frozen input',
    `location.pathname === ${JSON.stringify(amount)} && document.querySelector('${detail}')?.textContent.includes(${JSON.stringify(fixture.inputId)})`);
  await open(state);
  await check('Chromium opens independent observation windows and focuses the deep link',
    `document.activeElement?.id === 'observations' && document.querySelector('${detail}')?.textContent.includes('600000000')`);
  await command('Emulation.setDeviceMetricsOverride',{width:390,height:844,deviceScaleFactor:1,mobile:false});
  await check('Chromium compact findings keep overflow inside the counts table',
    "innerWidth === 390 && document.documentElement.scrollWidth <= innerWidth");
  await open(fixture.unsupported);
  await check('Chromium renders unsupported checks as visible findings',
    "document.querySelectorAll('tbody tr').length === 3 && document.body.innerText.includes('State · unsupported')");
  await open(fixture.uncertain);
  await check('Chromium renders uncertainty separately from unsupported',
    "document.body.innerText.includes('State · more evidence needed')");

  // Hold a successful real response after the network completes, ignoring the browser abort
  // on purpose. The app must reject it after its session has been invalidated.
  await open(fixture.path);
  await check('Chromium returns to the original published list before the response race',
    `!!document.querySelector('a[href="${amount}"]')`);
  await evaluate(`(() => {
    const original = window.fetch.bind(window);
    const queued = [];
    window.rr13Pending = 0;
    window.rr13Release = () => queued.splice(0).forEach(release => release());
    window.fetch = async (input, options) => {
      if (input !== ${JSON.stringify('/api/v1'+amount)}) return original(input, options);
      const response = await original(input, {...options, signal:undefined});
      if (!response.ok) return response;
      return new Promise(resolve => {
        queued.push(() => resolve(response));
        window.rr13Pending++;
      });
    };
  })()`);
  await click(`a[href="${amount}"]`);
  await check('Chromium holds a successful findings response before invalidation',
    "window.rr13Pending > 0 && document.body.innerText.includes('Opening evidence')");
  const loggedOut = await evaluate(`(async () => {
    const csrf = await fetch('/api/csrf').then(response=>response.json());
    const result = await fetch('/api/auth/logout',{method:'POST',headers:{[csrf.headerName]:csrf.token}});
    window.dispatchEvent(new Event('pageshow'));
    return result.ok;
  })()`);
  if (!loggedOut) throw new Error('Fixture logout failed');
  await check('Chromium removes the findings view when the session is denied',
    "document.body.innerText.includes('Sign in to continue') && !document.querySelector('article')");
  await evaluate('window.rr13Release()');
  await delay(250);
  await check('Chromium denies the late successful response after sign-out',
    `document.body.innerText.includes('Sign in to continue') && !document.querySelector('${detail}') && !document.body.innerText.includes(${JSON.stringify(fixture.expectedAmount)})`);
  }
} catch {
  console.error('Browser assertion failed while '+stage);
  process.exitCode = 1;
} finally {
  console.log(JSON.stringify(passes));
  if (closeBrowser && socket.readyState === WebSocket.OPEN) {
    await Promise.race([closeBrowser(), stopped]).catch(() => {});
    await Promise.race([stopped, delay(4000)]).catch(() => {});
  }
  socket?.close();
  if (browser.exitCode === null && browser.signalCode === null) browser.kill();
  await stopped.catch(() => {});
}
