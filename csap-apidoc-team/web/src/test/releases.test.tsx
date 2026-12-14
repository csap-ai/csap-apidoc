import { describe, expect, it } from 'vitest';
import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { db } from '@/mock/db';
import { loginAs, renderApp } from './helpers';

const rowOf = (el: HTMLElement) => el.closest('tr') as HTMLTableRowElement;

describe('发布记录', () => {
  it('时间线按当前环境,破坏性的行标红,展开看差异', async () => {
    loginAs('admin', 'multi');
    renderApp('/releases?env=dev');
    const user = userEvent.setup();
    const order = rowOf(await screen.findByText('order-service', { selector: 'a' }));
    const users = rowOf(screen.getByText('user-service', { selector: 'a' }));
    expect(order).toHaveClass('row-breaking');
    expect(users).not.toHaveClass('row-breaking');
    expect(order).toHaveTextContent('破坏性 1');
    expect(order).toHaveTextContent('2.3.0 → 2.4.0');
    expect(screen.queryByText('2.2.0 → 2.3.0')).toBeNull(); // 生产环境的记录不在开发环境里

    await user.click(within(order).getByRole('button', { name: /expand row|展开行/i }));
    const id = db.releases.find((r) => r.service === 'order-service' && r.env === 'dev')!.id;
    const detail = await screen.findByTestId(`release-changes-${id}`);
    const removed = rowOf(within(detail).getByText('返回字段被删除:data.remark'));
    expect(removed).toHaveClass('row-breaking');
    expect(rowOf(within(detail).getByText('新增返回字段:data.note'))).not.toHaveClass('row-breaking');
    expect(within(detail).getByText('下载本版快照')).toHaveAttribute('href', expect.stringContaining(`/releases/${id}/snapshot?side=new`));
  });

  it('只看破坏性变更', async () => {
    loginAs('admin', 'multi');
    renderApp('/releases?env=dev');
    const user = userEvent.setup();
    await screen.findByText('user-service', { selector: 'a' });
    await user.click(screen.getByRole('checkbox', { name: '只看破坏性变更' }));
    await waitFor(() => expect(screen.queryByText('user-service', { selector: 'a' })).toBeNull());
    expect(screen.getByText('order-service', { selector: 'a' })).toBeInTheDocument();
  });

  it('单环境:没有环境列', async () => {
    loginAs('admin', 'single');
    renderApp('/releases');
    await screen.findByText('order-service', { selector: 'a' });
    expect(screen.queryByRole('columnheader', { name: '环境' })).toBeNull();
  });

  it('Webhook 链接 /releases/:id 只看这一条', async () => {
    loginAs('admin', 'multi');
    const r = db.releases.find((x) => x.env === 'dev' && x.summary.breaking > 0)!;
    renderApp(`/releases/${r.id}?env=dev`);
    const card = await screen.findByTestId(`release-one-${r.id}`);
    expect(card).toHaveTextContent('返回字段被删除:data.remark');
    expect(screen.getByRole('link', { name: '查看全部发布记录' })).toBeInTheDocument();
  });

  it('看不到的记录提示无权查看', async () => {
    loginAs('wangwu', 'multi');
    const r = db.releases.find((x) => x.service === 'user-service')!;
    renderApp(`/releases/${r.id}?env=dev`);
    expect(await screen.findByText('发布记录不存在或无权查看')).toBeInTheDocument();
  });

  it('维护者修改忽略清单;格式错误时给出行号', async () => {
    loginAs('zhangsan', 'multi');
    renderApp('/releases?env=dev');
    const user = userEvent.setup();
    const order = rowOf(await screen.findByText('order-service', { selector: 'a' }));
    await user.click(within(order).getByText('忽略清单'));
    const dlg = await screen.findByRole('dialog');
    const box = within(dlg).getByRole('textbox', { name: '忽略清单' });
    const save = () => user.click(within(dlg).getByRole('button', { name: /保\s*存/ }));
    await waitFor(() => expect(within(dlg).getByRole('button', { name: /保\s*存/ })).toBeEnabled());
    await user.type(box, 'a b c d');
    await save();
    expect(await screen.findByText(/忽略清单第 1 行/)).toBeInTheDocument();
    await user.clear(box);
    await user.type(box, '* field.removed data.remark');
    await save();
    await waitFor(() => expect(db.ignores['order-service']?.rules).toBe('* field.removed data.remark'));
    // 已有记录按新清单重算,列表重新拉
    await waitFor(() => expect(rowOf(screen.getByText('order-service', { selector: 'a' }))).not.toHaveClass('row-breaking'));
    expect(rowOf(screen.getByText('order-service', { selector: 'a' }))).toHaveTextContent('已忽略 1');
  });

  it('只读成员只能看忽略清单', async () => {
    loginAs('wangwu', 'multi');
    renderApp('/releases?env=dev');
    const user = userEvent.setup();
    const order = rowOf(await screen.findByText('order-service', { selector: 'a' }));
    await user.click(within(order).getByText('忽略清单'));
    const dlg = await screen.findByRole('dialog');
    expect(await within(dlg).findByText('只有该项目的维护者和管理员可以修改')).toBeInTheDocument();
    expect(within(dlg).getByRole('button', { name: /保\s*存/ })).toBeDisabled();
  });
});
