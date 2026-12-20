export async function verifyOrbit({ open, check, evaluate, command, saveScreenshot }) {
  const cards = `[...document.querySelectorAll('h3')]
    .filter(heading => /The (payment|order) story/.test(heading.textContent))
    .map(heading => heading.parentElement.getBoundingClientRect())`;
  const gap = `(() => {
    const [provider, application] = ${cards};
    return application.left - provider.right;
  })()`;
  const focused = name => `document.activeElement.matches('button') &&
    document.activeElement.textContent.trim() === ${JSON.stringify(name)}`;
  const key = async (name, code, text) => {
    const event = {key:name, code:name === ' ' ? 'Space' : name,
      windowsVirtualKeyCode:code, nativeVirtualKeyCode:code};
    await command('Input.dispatchKeyEvent', text ? {...event, type:'keyDown', text} : {...event, type:'rawKeyDown'});
    await command('Input.dispatchKeyEvent', {...event, type:'keyUp'});
  };
  const tabTo = async name => {
    for (let count = 0; count < 20; count++) {
      if (await evaluate(focused(name))) return;
      await key('Tab', 9);
    }
    throw new Error(`Demo control was unreachable by Tab: ${name}`);
  };

  await open('/example');
  await check('The example displays both evidence cards without the animated lens',
    `${cards}.length === 2 && !document.querySelector('canvas')
      && ![...document.querySelectorAll('button')].some(button => /turn lens|motion/i.test(button.textContent))`);

  for (const width of [1280, 1024, 768, 390, 320]) {
    await command('Emulation.setDeviceMetricsOverride', {width, height:900, deviceScaleFactor:1, mobile:false});
    await check(`The evidence and synthetic label fit at ${width}px`, `(() => {
      const label = [...document.querySelectorAll('p')].find(p => p.textContent.includes('no analysis has run'));
      const evidence = ${cards};
      return innerWidth === ${width} && document.documentElement.scrollWidth <= innerWidth && evidence.length === 2
        && evidence.every(card => card.left >= 0 && card.right <= innerWidth
          && card.bottom <= label.getBoundingClientRect().top);
    })()`);
    await saveScreenshot(width);
  }

  const initialGap = await evaluate(gap);
  await tabTo('Spread evidence');
  await key(' ', 32, ' ');
  await check('Spread keeps its name and focus while changing the card gap at 320px',
    `${focused('Spread evidence')} && document.activeElement.getAttribute('aria-pressed') === 'true' && ${gap} > ${initialGap}`);
  await tabTo('Application source');
  await key('Enter', 13, '\r');
  await check('Application source reveals its saved order state and holds keyboard focus',
    `${focused('Application source')} && document.activeElement.getAttribute('aria-pressed') === 'true' &&
      [...document.querySelectorAll('[aria-live=polite] dt')].some(term =>
        term.textContent === 'Order state' && term.nextElementSibling?.textContent === 'awaiting_payment' &&
        !term.closest('[aria-hidden=true]'))`);
  await command('Emulation.setEmulatedMedia', {features:[{name:'forced-colors',value:'active'}]});
  await check('Forced colors preserves a non-color cue for the selected evidence source', `(() => {
    const group = document.querySelector('[aria-label="Inspect a saved source"]');
    return matchMedia('(forced-colors: active)').matches &&
      getComputedStyle(group.querySelector('[aria-pressed=true]')).textDecorationLine === 'underline' &&
      getComputedStyle(group.querySelector('[aria-pressed=false]')).textDecorationLine === 'none';
  })()`);
  await tabTo('Reset');
  await key('Enter', 13, '\r');
  await check('Reset keeps focus and restores the original spacing and provider source',
    `${focused('Reset')} && ${gap} === ${initialGap} && [...document.querySelectorAll('button[aria-pressed=true]')]
      .some(button => button.textContent.trim() === 'Provider source')`);
}
