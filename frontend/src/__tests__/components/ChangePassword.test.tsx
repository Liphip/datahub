import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import ChangePassword from '../../components/ChangePassword';
import api from '../../services/api';

vi.mock('../../services/api', () => ({ default: { changePassword: vi.fn() } }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));

const fill = (repeated: string) => {
  render(<ChangePassword onClose={() => {}} />);
  fireEvent.change(screen.getByLabelText('ownPassword.current'), { target: { value: 'old-password' } });
  fireEvent.change(screen.getByLabelText('ownPassword.new'), { target: { value: 'new-password' } });
  fireEvent.change(screen.getByLabelText('ownPassword.repeat'), { target: { value: repeated } });
  fireEvent.click(screen.getByText('common.save'));
};

describe('ChangePassword', () => {
  beforeEach(() => { vi.mocked(api.changePassword).mockReset(); });

  it('sends the current and the new password', async () => {
    vi.mocked(api.changePassword).mockResolvedValue();
    fill('new-password');
    expect((await screen.findByRole('status')).textContent).toBe('ownPassword.done');
    expect(api.changePassword).toHaveBeenCalledWith('old-password', 'new-password');
  });

  it('sends nothing when the repetition differs', async () => {
    fill('other');
    await waitFor(() => expect(screen.getByRole('alert').textContent).toBe('ownPassword.different'));
    expect(api.changePassword).not.toHaveBeenCalled();
  });

  it('says that the current password is wrong', async () => {
    vi.mocked(api.changePassword).mockRejectedValue(Object.assign(new Error('refused'), { response: { status: 403 } }));
    fill('new-password');
    expect((await screen.findByRole('alert')).textContent).toBe('ownPassword.wrong');
  });
});
