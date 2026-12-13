import { useState } from 'react';
import { Card, Empty, Select, Space, Switch, Table, Tag, Typography } from 'antd';
import { permissionApi, serviceApi } from '@/api/endpoints';
import type { ApiMinRole, ServicePermissionApi, ServicePermissionMember, ServiceRoleOverride } from '@/api/types';
import { useAuth } from '@/auth/AuthContext';
import { isServiceMaintainer } from '@/auth/permissions';
import { useLoad } from '@/utils/useLoad';
import { showError } from '@/utils/errors';
import { t, tDyn } from '@/i18n';

const OVERRIDES: ServiceRoleOverride[] = ['VIEWER', 'DEVELOPER', 'MAINTAINER', 'NONE'];
const MIN_ROLES: ApiMinRole[] = ['DEVELOPER', 'MAINTAINER'];

/** 服务级角色覆盖、敏感接口与规则锁定 */
export default function PermissionsTab() {
  const { me } = useAuth();
  const services = useLoad(() => serviceApi.list(), []);
  const manageable = (services.data ?? []).filter((s) => s.projectId != null && isServiceMaintainer(me, s));
  const [picked, setPicked] = useState<string>();
  const service = picked ?? manageable[0]?.service;
  const perms = useLoad(() => permissionApi.get(service!), [service], { skip: !service });
  const data = perms.data?.service === service ? perms.data : undefined;

  const run = async (change: Promise<unknown>) => {
    try {
      await change;
      void perms.reload();
    } catch (e) {
      showError(e);
    }
  };
  const setApi = (a: ServicePermissionApi, v: Partial<Pick<ServicePermissionApi, 'minRole' | 'rulesLocked'>>) =>
    run(permissionApi.setApi(service!, { apiKey: a.apiKey, minRole: a.minRole, rulesLocked: a.rulesLocked, ...v }));

  if (!services.loading && !service) return <Empty description={t('perm.noService')} />;

  return (
    <Space direction="vertical" style={{ width: '100%' }} size="middle">
      <Select
        showSearch
        style={{ width: 260 }}
        aria-label={t('perm.pickService')}
        placeholder={t('perm.pickService')}
        value={service}
        onChange={setPicked}
        options={manageable.map((s) => ({ value: s.service, label: s.service }))}
      />
      <Card size="small" title={t('perm.members')} extra={data && !data.canManageMembers && <Typography.Text type="secondary">{t('perm.membersReadonly')}</Typography.Text>}>
        <Table<ServicePermissionMember>
          size="small"
          rowKey="userId"
          loading={perms.loading}
          pagination={false}
          scroll={{ x: 560 }}
          dataSource={data?.members ?? []}
          columns={[
            { title: t('perm.user'), dataIndex: 'displayName', render: (n: string, m) => <>{n} <Typography.Text type="secondary">{m.username}</Typography.Text></> },
            { title: t('perm.projectRole'), dataIndex: 'projectRole', width: 110, render: (r: string) => tDyn('perm.role', r) },
            { title: t('perm.override'), width: 190, render: (_, m) => (m.admin
              ? <Typography.Text type="secondary">{t('perm.adminUnlimited')}</Typography.Text>
              : (
                <Select
                  size="small"
                  style={{ width: 170 }}
                  aria-label={`${t('perm.override')} ${m.username}`}
                  disabled={!data?.canManageMembers}
                  value={m.override ?? ''}
                  options={[{ value: '', label: t('perm.inherit') }, ...OVERRIDES.map((r) => ({ value: r, label: tDyn('perm.role', r) }))]}
                  onChange={(v) => run(permissionApi.setMember(service!, m.userId, (v || null) as ServiceRoleOverride | null))}
                />
              )) },
            { title: t('perm.effective'), dataIndex: 'effectiveRole', width: 100, render: (r: string) => <Tag color={r === 'NONE' ? 'red' : undefined}>{tDyn('perm.role', r)}</Tag> },
          ]}
        />
      </Card>
      <Card size="small" title={t('perm.apis')}>
        <Table<ServicePermissionApi>
          size="small"
          rowKey="apiKey"
          loading={perms.loading}
          scroll={{ x: 640 }}
          pagination={{ pageSize: 20, hideOnSinglePage: true }}
          dataSource={data?.apis ?? []}
          columns={[
            { title: t('perm.api'), dataIndex: 'apiKey', render: (k: string, a) => (
              <>
                <div>{a.title || k.split('.').slice(-2).join('.')} {!a.inDoc && <Tag>{t('perm.notInDoc')}</Tag>}</div>
                <Typography.Text type="secondary" className="mono">{a.methods.join(',')} {a.paths.join(', ')}</Typography.Text>
              </>
            ) },
            { title: t('perm.minRole'), width: 170, render: (_, a) => (
              <Select
                size="small"
                style={{ width: 150 }}
                aria-label={`${t('perm.minRole')} ${a.apiKey}`}
                value={a.minRole ?? ''}
                options={[{ value: '', label: t('perm.minRole.all') }, ...MIN_ROLES.map((r) => ({ value: r, label: tDyn('perm.minRole', r) }))]}
                onChange={(v) => setApi(a, { minRole: (v || null) as ApiMinRole | null })}
              />
            ) },
            { title: t('perm.locked'), width: 150, render: (_, a) => (
              <Switch checked={a.rulesLocked} aria-label={`${t('perm.locked')} ${a.apiKey}`} onChange={(v) => setApi(a, { rulesLocked: v })} />
            ) },
          ]}
        />
      </Card>
    </Space>
  );
}
