export async function verifyOrbit({ open, check, evaluate, command, saveScreenshot }) {
  const cards = `[...document.querySelectorAll('h3')]
    .filter(heading => /The (payment|order) story/.test(heading.textContent))
    .map(heading => heading.parentElement.getBoundingClientRect())`;
  const gap = `(() => {
    const [provider, application] = ${cards};
    return application.left - provider.right;
  })()`;
  const press = name => evaluate(`[...document.querySelectorAll('button')].find(button =>
    button.textContent.trim() === ${JSON.stringify(name)})?.click()`);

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
  await press('Spread evidence');
  await check('Spreading evidence increases the gap at 320px',
    `${gap} > ${initialGap} && !!document.querySelector('section[data-spread=true]')`);
  await press('Application source');
  await check('Application source reveals its saved evidence',
    "document.querySelector('[aria-live=polite]')?.textContent.includes('Independent order expectation') && document.body.innerText.includes('order_demo')");
  await press('Reset');
  await check('Reset restores the original spacing and provider source',
    `${gap} === ${initialGap} && [...document.querySelectorAll('button[aria-pressed=true]')]
      .some(button => button.textContent.trim() === 'Provider source')`);
}
