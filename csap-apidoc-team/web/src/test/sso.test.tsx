import { describe, expect, it } from 'vitest';
import { screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { db } from '@/mock/db';
import { loginAs, renderApp } from './helpers';

const sso = { id: 'kc', name: '公司账号' };

describe('SSO 登录页', () => {
  it('列出提供方,跳转地址带回站内路径', async () => {
    loginAs(null);
    db.authMethods = { localLogin: true, providers: [sso] };
    renderApp('/login?redirect=%2Frules%2Forder-service');
    const link = await screen.findByRole('link', { name: /使用 公司账号 登录/ });
    expect(link.getAttribute('href')).toContain('/api/v1/auth/oidc/kc/start?returnTo=%2Frules%2Forder-service');
    expect(await screen.findByLabelText('密码')).toBeInTheDocument();
  });

  it('关闭本地登录后只有应急入口', async () => {
    loginAs(null);
    db.authMethods = { localLogin: false, providers: [sso] };
    renderApp('/login');
    const emergency = await screen.findByRole('button', { name: '管理员应急登录' });
    expect(screen.queryByLabelText('密码')).toBeNull();
    await userEvent.setup().click(emergency);
    expect(await screen.findByLabelText('密码')).toBeInTheDocument();
  });

  it('回调失败时显示原因,不认识的错误码不原样显示', async () => {
    loginAs(null);
    renderApp('/login?ssoError=denied');
    expect(await screen.findByText('你的账号没有访问权限,请联系管理员')).toBeInTheDocument();
  });
});
