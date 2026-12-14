import { describe, expect, it } from 'vitest';
import { screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { db } from '@/mock/db';
import { canApprove, canWrite } from '@/auth/permissions';
import { loginAs, pickOption, projectId, renderApp, userId } from './helpers';

const KEY = 'com.demo.order.OrderController.create';
const developer = () => db.users.find((u) => u.username !== 'admin' && db.members.some((m) => m.userId === u.id && m.role === 'DEVELOPER' && m.projectId === projectId('订单')))!.username;

describe('细粒度权限', () => {
  const openTab = async () => {
    renderApp('/admin/permissions');
    return userEvent.setup({ delay: null });
  };

  it('管理页:设置成员在服务上的角色', async () => {
    loginAs('admin');
    const dev = developer();
    const user = await openTab();
    await pickOption(user, await screen.findByLabelText(`本服务覆盖 ${dev}`, { selector: 'input' }), '不可见');
    await waitFor(() => expect(db.serviceRoles).toEqual([{ service: 'order-service', userId: userId(dev), role: 'NONE' }]));
  });

  it('管理页:设置接口可见范围和规则锁定', async () => {
    loginAs('admin');
    const user = await openTab();
    await pickOption(user, await screen.findByLabelText(`可见范围 ${KEY}`, { selector: 'input' }), '仅维护者');
    await waitFor(() => expect(db.apiAcls[0]).toMatchObject({ apiKey: KEY, minRole: 'MAINTAINER', rulesLocked: false }));
    await user.click(screen.getByLabelText(`规则仅维护者可改 ${KEY}`));
    await waitFor(() => expect(db.apiAcls[0]).toMatchObject({ apiKey: KEY, minRole: 'MAINTAINER', rulesLocked: true }));
  });

  it('规则页:锁定的规则,开发不能修改', async () => {
    loginAs('admin');
    const dev = developer();
    loginAs(dev);
    db.apiAcls.push({ service: 'order-service', apiKey: KEY, minRole: null, rulesLocked: true });
    renderApp(`/rules/order-service?key=${KEY}`);
    expect(await screen.findByText('规则已锁定')).toBeInTheDocument();
    await waitFor(() => expect(screen.getByRole('button', { name: /修改此规则/ })).toBeDisabled());
  });

  it('按钮按服务级有效角色判断', () => {
    const me = { id: 1, username: 'v', displayName: 'v', orgRole: 'MEMBER' as const, projects: [{ id: 7, name: 'p', role: 'VIEWER' as const, maxServiceRole: 'DEVELOPER' as const }] };
    expect(canWrite(me, 7)).toBe(true);
    expect(canApprove(me, { projectId: 7, author: { id: 2, displayName: 'a' }, myRole: 'MAINTAINER' })).toBe(true);
    expect(canApprove(me, { projectId: 7, author: { id: 2, displayName: 'a' }, myRole: null })).toBe(false);
  });
});
