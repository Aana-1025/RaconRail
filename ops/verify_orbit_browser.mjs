export async function verifyOrbit({ open, check, evaluate, command, saveScreenshot }) {
  const canvas = "document.querySelector('canvas')";
  const scene = "document.querySelector('section[data-playing]')";
  const rendered = `${canvas}?.dataset.painted === 'true'`;
  const press = name => evaluate(`[...document.querySelectorAll('button')].find(button =>
    button.textContent.includes(${JSON.stringify(name)}))?.click()`);
  const revealLens = () => evaluate(`${canvas}?.scrollIntoView({block:'center'})`);

  await open('/example');
  await check('Orbit renders the mandatory WebGL lens', rendered);
  await press('Pause motion');
  await check('Orbit pauses decorative motion', `${scene}.dataset.playing === 'false'`);
  const clip = await evaluate(`(() => {
    const { x, y, width, height } = ${canvas}.getBoundingClientRect();
    return { x: x+scrollX, y:y+scrollY, width, height, scale:1 };
  })()`);
  const capture = () => command('Page.captureScreenshot', { format:'png', clip });
  const initial = await capture();
  await press('Turn lens');
  await check('Turn lens updates the selected perspective while paused',
    "!!document.querySelector('[data-angle=\"45\"]')");
  await evaluate('new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)))');
  const turned = await capture();
  await check('Turn lens changes rendered pixels', String(initial.data !== turned.data));
  await press('Reset');
  await check('Reset returns the lens to its starting perspective', "!!document.querySelector('[data-angle=\"0\"]')");

  for (const width of [1280,1024,768,390,320]) {
    await command('Emulation.setDeviceMetricsOverride',{width,height:900,deviceScaleFactor:1,mobile:false});
    await revealLens();
    await check(`Orbit at ${width}px retains 3D and keeps the page within its viewport`,
      `innerWidth === ${width} && ${rendered} && document.documentElement.scrollWidth <= innerWidth`);
    await check(`Orbit at ${width}px keeps the synthetic label below the evidence cards`,
      `(() => {
        const label = [...document.querySelectorAll('p')].find(p => p.textContent.includes('no analysis has run'));
        const cards = [...document.querySelectorAll('h3')].filter(h => /The (payment|order) story/.test(h.textContent));
        return cards.length === 2 && cards.every(h => h.parentElement.getBoundingClientRect().bottom
          <= label.getBoundingClientRect().top);
      })()`);
    await saveScreenshot(width);
  }

  await press('Resume motion');
  await command('Emulation.setEmulatedMedia',{features:[{name:'prefers-reduced-motion',value:'reduce'}]});
  await check('Live OS reduced motion stops decoration while WebGL remains available',
    `${scene}.dataset.playing === 'false' && ${rendered}`);
  await evaluate(`${canvas}.getContext('webgl2').getExtension('WEBGL_lose_context').loseContext()`);
  await check('A real context loss exposes the CSS lens', `!${canvas}?.dataset.painted &&
    getComputedStyle(document.querySelector('[data-angle]')).visibility === 'visible'`);
  await press('Application source');
  await check('Native source inspection still works after context loss',
    "document.body.innerText.includes('Independent order expectation') && document.body.innerText.includes('order_demo')");
  await evaluate(`document.querySelector('nav a[href="/guide"]').click()`);
  await check('Leaving the example route detaches the scene', `location.pathname === '/guide' && !${canvas}`);
  await command('Network.enable');
  await command('Network.setCacheDisabled',{cacheDisabled:true});
  await command('Network.setBlockedURLs',{urls:['*/assets/comparison-lens-*.js']});
  await open('/example');
  await evaluate("document.querySelector('[data-angle]')?.scrollIntoView({block:'center'})");
  await check('Failed 3D import retains the comparison lens and native controls',
    `!${canvas} && !!document.querySelector('[data-lens-load-failed]') &&
    getComputedStyle(document.querySelector('[data-angle]')).visibility === 'visible'`);
  await press('Application source');
  await check('Source inspection is available when the 3D module cannot load',
    "document.body.innerText.includes('Independent order expectation')");
}
