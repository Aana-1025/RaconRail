export async function verifyHistory(fixture,{open,check,click,evaluate,command}) {
  const {casePath,left,right,failed,firstInput,secondInput}=fixture;
  const history=casePath+'/history';
  const compare=casePath+'/compare';
  const pair=`${compare}?left=${left}&right=${right}`;
  const literal=JSON.stringify;
  const hasLink=path=>`!!document.querySelector(${literal(`a[href="${path}"]`)})`;
  const heading=name=>`document.querySelector('h1')?.textContent === ${literal(name)}`;
  const context="document.querySelector('[aria-label=\"Run and evidence context\"]')";

  await open(casePath);
  await check('case opens its history via a real browser link',hasLink(history));
  await click(`a[href="${history}"]`);
  await check('history exposes both immutable inputs and the latest failed run',
    `${heading('Input and run history')} && ${hasLink(casePath+'/inputs/'+firstInput)} &&
     ${hasLink(casePath+'/inputs/'+secondInput)} && ${hasLink(casePath+'/runs/'+failed)} &&
     document.querySelector('[data-run-state="FAILED"]')?.textContent.includes(${literal(failed)})`);
  await click(`a[href="${compare}"]`);
  await check('comparison starts empty without selecting the latest result',
    `${heading('Compare frozen runs')} && location.search === '' && !document.querySelector('table')`);
  await click(`a[href="${history}"]`);
  await check('history offers an explicit first published selection',hasLink(compare+'?left='+left));
  await click(`a[href="${compare}?left=${left}"]`);
  await check('selecting one run retains a single explicit selection',
    `location.search === ${literal('?left='+left)} && !document.querySelector('table')`);
  await click(`a[href="${history}?left=${left}"]`);
  await check('history preserves the first selection while choosing the second',hasLink(pair));
  await click(`a[href="${pair}"]`);
  await check('comparison attributes changed coverage and exact context to each frozen run',
    `location.search === ${literal('?left='+left+'&right='+right)}
      && ${context}?.textContent.includes(${literal(firstInput)})
      && ${context}?.textContent.includes(${literal(secondInput)})
      && [...document.querySelectorAll('tr[data-changed]')].some(row=>row.textContent.includes('Provider coverage')
        && row.textContent.includes('complete') && row.textContent.includes('selected'))
      && [...document.querySelectorAll('tr[data-changed]')].some(row=>row.textContent.includes('Grace')
        && row.textContent.includes('60000000') && row.textContent.includes('120000000'))`);
  await check('comparison shows independently qualified counts and original findings links',
    `${hasLink(casePath+'/runs/'+left+'/findings')} && ${hasLink(casePath+'/runs/'+right+'/findings')}
      && document.querySelector('[aria-label="Independent counts by check"]')?.textContent.includes('Discrepancy 1')
      && document.body.innerText.includes('A lower count does not establish a repair')`);
  await evaluate(`[...document.querySelectorAll('button')].find(button=>button.textContent==='Swap sides')?.click()`);
  await check('swapping changes only the explicit viewed pair',`location.search===${literal('?left='+right+'&right='+left)}
    && document.querySelector('tbody tr td')?.textContent.includes(${literal(secondInput)})`);
  await command('Page.reload');
  await check('reloading preserves the swapped selection and its frozen input',
    `location.search===${literal('?left='+right+'&right='+left)}
      && document.querySelector('tbody tr td')?.textContent.includes(${literal(secondInput)})`);
  await command('Emulation.setDeviceMetricsOverride',{width:390,height:844,deviceScaleFactor:1,mobile:false});
  await check('comparison confines compact overflow to its table',
    "innerWidth === 390 && !!document.querySelector('table') && document.documentElement.scrollWidth <= innerWidth");
  await open(compare+'?left='+left+'&right='+failed);
  await check('failed selection shows a safe repair without substituting an outcome',
    "document.body.innerText.includes('A selected run is unavailable for comparison') && !document.querySelector('table')");
  await open(history+'?rerun='+left);
  await check('exact rerun review shows the chosen original reference before submission',
    `document.querySelector('section[aria-labelledby="exact-rerun-heading"]')?.textContent.includes(${literal(fixture.oldReference)})
      && location.pathname === ${literal(history)}`);
  await evaluate(`[...document.querySelectorAll('button')].find(button=>button.textContent==='Start exact rerun')?.click()`);
  await check('explicit rerun opens a different run tied to the exact original tuple',
    `(async () => {
      if (!location.pathname.startsWith(${literal(casePath+'/runs/')})) return false;
      if (location.pathname.endsWith(${literal('/'+left)})) return false;
      const response=await fetch('/api/v1'+location.pathname);
      if (!response.ok) return false;
      const rerun=await response.json();
      return rerun.state==='PUBLISHED' && rerun.inputVersionId===${literal(firstInput)}
        && rerun.configDigest===${literal(fixture.oldDigest)} && rerun.referenceAt===${literal(fixture.oldReference)};
    })()`);
}
