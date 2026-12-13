// 告警:正在告警的接口 + 阈值规则。
import { useState } from 'react';
import { Button, Card, Empty, Form, Input, InputNumber, Modal, Popconfirm, Select, Space, Switch, Table, Tag } from 'antd';
import { metricsApi, projectApi, serviceApi } from '@/api/endpoints';
import type { MetricAlert, MetricKind, MetricRule, MetricRuleInput } from '@/api/types';
import { useAuth } from '@/auth/AuthContext';
import { canManagePermissions, canManageProject, isAdmin, isServiceMaintainer } from '@/auth/permissions';
import { useEnv } from '@/env/EnvContext';
import { useLoad } from '@/utils/useLoad';
import { showError } from '@/utils/errors';
import { fmtTime } from '@/utils/format';
import { t, tDyn } from '@/i18n';
import { fmtNum } from './LineChart';

const METRICS: MetricKind[] = ['P95', 'P99', 'ERROR_RATE'];
const condition = (metric: MetricKind, threshold: number) => `${tDyn('monitor.metric', metric)} > ${fmtNum(threshold)}`;

export default function Alerts() {
  const { me } = useAuth();
  const { envs, multi, nameOf } = useEnv();
  const rules = useLoad(() => metricsApi.rules(), []);
  const firing = useLoad(() => metricsApi.alerts(), []);
  const projects = useLoad(() => projectApi.list(), []);
  const services = useLoad(() => serviceApi.list(), []);
  const [editing, setEditing] = useState<MetricRule | 'new' | null>(null);
  const [form] = Form.useForm<MetricRuleInput>();
  const projectId = Form.useWatch('projectId', form);
  const metric = Form.useWatch('metric', form);

  const projectName = (id: number | null) => (id == null ? t('monitor.rule.allProjects') : projects.data?.find((p) => p.id === id)?.name ?? String(id));
  // 指定了服务的规则按服务上的有效角色,不指定服务的按项目角色
  const managedServices = (services.data ?? []).filter((s) => isServiceMaintainer(me, s));
  const mine = (projects.data ?? []).filter((p) => canManageProject(me, p.id) || managedServices.some((s) => s.projectId === p.id));
  const canManageRule = (r: MetricRule) => {
    if (r.projectId == null) return isAdmin(me);
    if (!r.service) return canManageProject(me, r.projectId);
    return isServiceMaintainer(me, services.data?.find((s) => s.service === r.service));
  };

  const open = (r: MetricRule | 'new') => {
    setEditing(r);
    form.resetFields();
    form.setFieldsValue(r === 'new'
      ? { metric: 'P95', threshold: 1000, windowMinutes: 5, minRequests: 20, enabled: true, projectId: isAdmin(me) ? null : mine[0]?.id ?? null, service: null, env: null }
      : r);
  };
  const save = async (v: MetricRuleInput) => {
    const body = { ...v, projectId: v.projectId ?? null, service: v.service ?? null, env: v.env ?? null };
    try {
      if (editing === 'new') await metricsApi.createRule(body);
      else await metricsApi.updateRule((editing as MetricRule).id, body);
      setEditing(null);
      void rules.reload();
      void firing.reload();
    } catch (e) { showError(e); }
  };

  return (
    <Space direction="vertical" size="middle" style={{ width: '100%' }}>
      <Card size="small" title={t('monitor.firing')} extra={<a onClick={() => void firing.reload()}>{t('common.refresh')}</a>}>
        <Table<MetricAlert>
          size="small"
          rowKey={(a) => `${a.ruleId} ${a.env} ${a.service} ${a.method} ${a.path}`}
          loading={firing.loading}
          dataSource={firing.data ?? []}
          pagination={false}
          scroll={{ x: 800 }}
          locale={{ emptyText: <Empty description={t('monitor.firingEmpty')} /> }}
          columns={[
            { title: t('common.name'), dataIndex: 'ruleName', width: 160 },
            { title: t('monitor.endpoint'), render: (_, a) => <span className="mono">{a.method} {a.path}</span> },
            { title: t('common.service'), dataIndex: 'service', width: 160 },
            ...(multi ? [{ title: t('monitor.rule.env'), dataIndex: 'env', width: 90, render: (k: string) => <Tag>{nameOf(k)}</Tag> }] : []),
            { title: t('monitor.rule.metric'), width: 200, render: (_, a) => condition(a.metric, a.threshold) },
            { title: t('monitor.rule.value'), dataIndex: 'value', width: 100, render: fmtNum },
            { title: t('monitor.rule.since'), dataIndex: 'since', width: 170, render: fmtTime },
          ]}
        />
      </Card>
      <Card size="small" title={t('monitor.rules')}
        extra={canManagePermissions(me) && <Button type="primary" size="small" onClick={() => open('new')}>{t('monitor.newRule')}</Button>}>
        <Table<MetricRule>
          size="small"
          rowKey="id"
          loading={rules.loading}
          dataSource={rules.data ?? []}
          pagination={false}
          scroll={{ x: 800 }}
          columns={[
            { title: t('common.name'), dataIndex: 'name', width: 160 },
            { title: t('monitor.rule.scope'), render: (_, r) => `${projectName(r.projectId)} / ${r.service ?? t('monitor.rule.allServices')}` },
            ...(multi ? [{ title: t('monitor.rule.env'), dataIndex: 'env', width: 100, render: (k: string | null) => (k ? <Tag>{nameOf(k)}</Tag> : t('env.allEnvs')) }] : []),
            { title: t('monitor.rule.metric'), width: 200, render: (_, r) => condition(r.metric, r.threshold) },
            { title: t('monitor.rule.window'), dataIndex: 'windowMinutes', width: 130 },
            { title: t('monitor.rule.minRequests'), dataIndex: 'minRequests', width: 110 },
            { title: t('common.enabled'), dataIndex: 'enabled', width: 80, render: (en: boolean, r) => (
              <Switch size="small" checked={en} disabled={!canManageRule(r)}
                onChange={async (v) => { try { await metricsApi.updateRule(r.id, { enabled: v }); void rules.reload(); void firing.reload(); } catch (e) { showError(e); } }} />
            ) },
            { title: t('common.operation'), width: 120, render: (_, r) => (canManageRule(r) ? (
              <Space size="small">
                <a onClick={() => open(r)}>{t('common.edit')}</a>
                <Popconfirm title={t('common.confirmDelete')} okText={t('common.ok')} cancelText={t('common.cancel')}
                  onConfirm={async () => { try { await metricsApi.removeRule(r.id); void rules.reload(); void firing.reload(); } catch (e) { showError(e); } }}>
                  <a>{t('common.delete')}</a>
                </Popconfirm>
              </Space>
            ) : '-') },
          ]}
        />
      </Card>
      <Modal open={!!editing} title={editing === 'new' ? t('monitor.newRule') : t('common.edit')} onCancel={() => setEditing(null)}
        onOk={() => form.submit()} okText={t('common.save')} cancelText={t('common.cancel')}>
        <Form form={form} layout="vertical" onFinish={save}>
          <Form.Item name="name" label={t('common.name')} rules={[{ required: true, message: t('common.required') }]}><Input maxLength={128} /></Form.Item>
          <Form.Item name="projectId" label={t('common.project')}>
            <Select allowClear={isAdmin(me)} placeholder={t('monitor.rule.allProjects')} onChange={() => form.setFieldValue('service', null)}
              options={mine.map((p) => ({ value: p.id, label: p.name }))} />
          </Form.Item>
          <Form.Item name="service" label={t('common.service')}
            rules={[{ required: projectId != null && !canManageProject(me, projectId), message: t('common.required') }]}>
            <Select allowClear showSearch placeholder={t('monitor.rule.allServices')}
              options={managedServices.filter((s) => projectId == null || s.projectId === projectId).map((s) => ({ value: s.service, label: s.service }))} />
          </Form.Item>
          {multi && (
            <Form.Item name="env" label={t('monitor.rule.env')}>
              <Select allowClear placeholder={t('env.allEnvs')} options={envs.map((e) => ({ value: e.key, label: e.name }))} />
            </Form.Item>
          )}
          <Form.Item name="metric" label={t('monitor.rule.metric')}><Select options={METRICS.map((m) => ({ value: m, label: tDyn('monitor.metric', m) }))} /></Form.Item>
          <Form.Item name="threshold" label={t('monitor.rule.threshold')} rules={[{ required: true, message: t('common.required') }]}>
            <InputNumber min={0} max={metric === 'ERROR_RATE' ? 100 : 3_600_000} style={{ width: '100%' }} />
          </Form.Item>
          <Form.Item name="windowMinutes" label={t('monitor.rule.window')}><InputNumber min={1} max={60} precision={0} style={{ width: '100%' }} /></Form.Item>
          <Form.Item name="minRequests" label={t('monitor.rule.minRequests')} extra={t('monitor.rule.minRequestsHint')}><InputNumber min={1} max={1_000_000} precision={0} style={{ width: '100%' }} /></Form.Item>
          <Form.Item name="enabled" label={t('common.enabled')} valuePropName="checked"><Switch /></Form.Item>
        </Form>
      </Modal>
    </Space>
  );
}
