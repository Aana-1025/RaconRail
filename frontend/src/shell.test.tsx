import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { MemoryRouter } from 'react-router';
import { EvidencePlayground, Unavailable } from './shell';

describe('native synthetic shell', () => {
  it('spreads and gathers the evidence cards', () => {
    const {container}=render(<EvidencePlayground/>);
    const spread=screen.getByRole('button',{name:'Spread evidence'});
    fireEvent.click(spread);
    expect(screen.getByRole('button',{name:'Spread evidence'})).toBe(spread);
    expect(spread.getAttribute('aria-pressed')).toBe('true');
    expect(container.querySelector('section')?.getAttribute('data-spread')).toBe('true');
    fireEvent.click(spread);
    expect(screen.getByRole('button',{name:'Spread evidence'}).getAttribute('aria-pressed')).toBe('false');
  });
  it('keeps example status qualified and changes the inspected source', () => {
    render(<EvidencePlayground/>);
    expect(screen.getByText(/no analysis has run/)).toBeTruthy();
    fireEvent.click(screen.getByRole('button',{name:'Application source'}));
    expect(screen.getByRole('heading',{name:'Independent order expectation'})).toBeTruthy();
    expect(screen.getByText('Order state',{selector:'dt'}).nextElementSibling?.textContent).toBe('awaiting_payment');
    expect(screen.getByRole('button',{name:'Application source'}).getAttribute('aria-pressed')).toBe('true');
    fireEvent.click(screen.getByRole('button',{name:/03 Trace/}));
    expect(screen.getByRole('heading',{name:'Every question starts with a source.'})).toBeTruthy();
    fireEvent.click(screen.getByRole('button',{name:'Reset'}));
    expect(screen.getByRole('button',{name:'Provider source'}).getAttribute('aria-pressed')).toBe('true');
    expect(screen.queryByText('Order state',{selector:'dt'})).toBeNull();
  });
  it('presents evidence without the lens or decorative motion controls', () => {
    const {container}=render(<EvidencePlayground/>);
    expect(container.querySelector('canvas')).toBeNull();
    expect(screen.queryByRole('button',{name:/turn lens|motion/i})).toBeNull();
  });
  it('offers no file, credential or destructive form on later unavailable controls', () => {
    const {container}=render(<MemoryRouter><Unavailable/></MemoryRouter>);
    expect(screen.getByText(/Private case creation and reopening are available/)).toBeTruthy();
    expect(container.querySelector('input, form')).toBeNull();
    expect(screen.getByRole('link',{name:/Open private cases/}).getAttribute('href')).toBe('/cases');
  });
});
