import { describe, expect, it } from 'vitest';
import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { db } from '@/mock/db';
import { niceMax } from '@/pages/monitor/LineChart';
import { fillSeries } from '@/pages/monitor/Overview';
import { loginAs, renderApp } from './helpers';

const rowOf = (el: HTMLElement) => el.closest('tr') as HTMLTableRowElement;

describe('接口监控', () => {
  it('汇总、趋势图和按 P95 从慢到快的接口明细;点接口只看它', async () => {
    loginAs('admin', 'multi');
    renderApp('/monitor?env=dev');
    const user = userEvent.setup();
    const slow = await screen.findByText('POST /api/orders');
    const fast = screen.getByText('GET /api/orders/{id}');
    expect(rowOf(slow).compareDocumentPosition(rowOf(fast)) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    expect(screen.getByTestId('stat-P95 (ms)')).toHaveTextContent('620');
    expect(screen.getByRole('img', { name: '耗时(ms)' })).toBeInTheDocument();

    await user.click(fast);
    expect(await screen.findByText('只看:order-service GET /api/orders/{id}')).toBeInTheDocument();
    await waitFor(() => expect(screen.getByTestId('stat-P95 (ms)')).toHaveTextContent('35'));
  });

  it('没有数据时给出提示', async () => {
    loginAs('admin', 'multi');
    renderApp('/monitor?env=dev&service=user-service');
    expect((await screen.findAllByText('这段时间没有监控数据')).length).toBeGreaterThan(0);
  });

  // 弹窗在 jsdom 里渲染慢,新建和删除分开测,避免单个用例超时
  it('维护者新建告警规则', async () => {
    loginAs('zhangsan', 'multi');
    renderApp('/monitor?env=dev');
    const user = userEvent.setup();
    await user.click(await screen.findByRole('tab', { name: '告警' }));
    expect(await screen.findByText('POST /api/orders', { selector: 'span.mono' })).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: '新建规则' }));
    const dialog = await screen.findByRole('dialog');
    await user.type(within(dialog).getByLabelText('名称'), '太慢');
    await user.click(within(dialog).getByRole('button', { name: /保\s*存/ }));
    await screen.findByText('太慢', { selector: 'td' });
    expect(db.metricRules.at(-1)).toMatchObject({ name: '太慢', metric: 'P95', threshold: 1000, windowMinutes: 5, service: null });
  });

  it('维护者删除告警规则', async () => {
    loginAs('zhangsan', 'multi');
    renderApp('/monitor?env=dev');
    const user = userEvent.setup();
    await user.click(await screen.findByRole('tab', { name: '告警' }));
    await screen.findAllByText('订单慢接口', { selector: 'td' });
    await user.click(screen.getByText('删除'));
    await user.click(await screen.findByRole('button', { name: /确\s*定/ }));
    await waitFor(() => expect(db.metricRules).toHaveLength(0));
  });

  it('只读角色看不到新建按钮', async () => {
    loginAs('wangwu', 'multi');
    renderApp('/monitor?env=dev');
    const user = userEvent.setup();
    await user.click(await screen.findByRole('tab', { name: '告警' }));
    await screen.findAllByText('订单慢接口', { selector: 'td' });
    expect(screen.queryByRole('button', { name: '新建规则' })).toBeNull();
  });

  it('规则按钮按服务上的有效角色:被降级的维护者改不了该服务的规则', async () => {
    loginAs('zhangsan', 'multi');
    const me = db.users.find((u) => u.username === 'zhangsan')!;
    db.serviceRoles.push({ service: 'order-service', userId: me.id, role: 'DEVELOPER' });
    db.metricRules[0]!.service = 'order-service'; // 项目范围的规则仍按项目角色,这里要指定服务
    renderApp('/monitor?env=dev');
    const user = userEvent.setup();
    await user.click(await screen.findByRole('tab', { name: '告警' }));
    const cell = (await screen.findAllByText('订单慢接口', { selector: 'td' })).at(-1)!;
    expect(within(rowOf(cell)).queryByText('删除')).toBeNull();
    expect(within(rowOf(cell)).getByRole('switch')).toBeDisabled();
  });

  it('补齐空白时间段、刻度上限', () => {
    const { times, points } = fillSeries({ from: 0, to: 180_000, stepMillis: 60_000, total: {} as never, endpoints: [], series: [{ at: 60_000 } as never] });
    expect(times).toEqual([0, 60_000, 120_000]);
    expect(points.map((p) => !!p)).toEqual([false, true, false]);
    expect([0, 0.7, 3, 41, 100].map(niceMax)).toEqual([1, 1, 5, 50, 100]);
  });
});
