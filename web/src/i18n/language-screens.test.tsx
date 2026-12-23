import { screen } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import { setLanguage } from './index';
import { renderApp } from '@/test/render';

afterEach(() => {
  setLanguage('vi');
});

describe('English screens', () => {
  it('name the slot day button in English, with its visible date', async () => {
    setLanguage('en');
    renderApp('/slots', 'patient');

    const dayButton = await screen.findByRole('button', { name: /^Appointment day \d{2}\/\d{2}\/\d{4}$/ });
    expect(dayButton).toBeInTheDocument();
    expect(screen.getByText(/Pick a day and a specialty to see open slots/)).toBeInTheDocument();
  });
});
