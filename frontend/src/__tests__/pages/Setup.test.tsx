import { fireEvent, render, screen } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import Setup from '../../pages/Setup';

const register = vi.fn();
vi.mock('../../stores/auth', () => ({ useAuthStore: () => ({ register }) }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));

it('asks for the setup code when the installation has one', async () => {
  register.mockRejectedValueOnce(Object.assign(new Error('refused'), { response: { status: 403, data: { error: 'code' } } })).mockResolvedValueOnce(undefined);
  render(<Setup />);
  expect(screen.queryByLabelText('auth.setupCode')).toBeNull();
  fireEvent.change(screen.getByLabelText('auth.password'), { target: { value: 'start-pass-1' } });
  fireEvent.submit(screen.getByLabelText('auth.password').closest('form')!);
  fireEvent.change(await screen.findByLabelText('auth.setupCode'), { target: { value: '4f1c' } });
  fireEvent.submit(screen.getByLabelText('auth.password').closest('form')!);
  await vi.waitFor(() => expect(register).toHaveBeenLastCalledWith('admin@example.com', 'start-pass-1', 'Root Tenant', '4f1c'));
});
