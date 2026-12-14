// 发布记录(team-1.6 §1.9):跨服务时间线,行展开看差异;/releases/:id 只看这一条(Webhook 里的链接)。
import { useEffect, useState } from 'react';
import { Link, useParams } from 'react-router-dom';
import { Alert, Card, Checkbox, Empty, Select, Space, Spin, Table, Tag, Typography } from 'antd';
import { projectApi, releaseApi, serviceApi } from '@/api/endpoints';
import type { ReleaseRecord, ReleaseSummary } from '@/api/types';
import { PageTitle } from '@/components/common';
import { EnvTag } from '@/components/EnvSwitcher';
import { useEnv } from '@/env/EnvContext';
import { useLoad } from '@/utils/useLoad';
import { fmtTime } from '@/utils/format';
import { t } from '@/i18n';
import IgnoreModal, { type IgnoreTarget } from './IgnoreModal';
import ReleaseChanges from './ReleaseChanges';

const SIZE = 20;

export function SummaryTags({ summary }: { summary: ReleaseSummary }) {
  return (
    <span data-testid="release-summary">
      {summary.breaking > 0 && <Tag color="error">{t('release.level.breaking')} {summary.breaking}</Tag>}
      {summary.warning > 0 && <Tag color="warning">{t('release.level.warning')} {summary.warning}</Tag>}
      {summary.info > 0 && <Tag>{t('release.level.info')} {summary.info}</Tag>}
      {summary.ignored > 0 && <Tag bordered={false}>{t('release.ignored')} {summary.ignored}</Tag>}
    </span>
  );
}

const versions = (r: ReleaseRecord) =>
  r.previousDocVersion && r.previousDocVersion !== r.docVersion ? `${r.previousDocVersion} → ${r.docVersion ?? '-'}` : r.docVersion ?? '-';

/** 展开时才拉差异明细 */
function Detail({ id, version }: { id: number; version: number }) {
  const d = useLoad(() => releaseApi.get(id), [id, version]);
  return d.data ? <ReleaseChanges release={d.data} /> : <Spin />;
}

function One({ id, version, onIgnore }: { id: number; version: number; onIgnore: (t: IgnoreTarget) => void }) {
  const d = useLoad(() => releaseApi.get(id), [id, version], { silent: true });
  const { multi, find } = useEnv();
  if (d.loading) return <Spin />;
  const r = d.data;
  if (!r || d.error) return <Alert type="warning" showIcon message={t('release.notFound')} />;
  const env = find(r.env);
  return (
    <Card
      size="small"
      data-testid={`release-one-${r.id}`}
      title={(
        <Space wrap>
          <Link to={`/docs/${encodeURIComponent(r.service)}`} className="mono">{r.service}</Link>
          {multi && env && <EnvTag env={env} />}
          <span>{versions(r)}</span>
          <Typography.Text type="secondary">{fmtTime(r.at)}</Typography.Text>
          <SummaryTags summary={r.summary} />
        </Space>
      )}
      extra={<a onClick={() => onIgnore(r)}>{t('release.ignoreRules')}</a>}
    >
      <ReleaseChanges release={r} />
    </Card>
  );
}

function Timeline({ version, onIgnore }: { version: number; onIgnore: (t: IgnoreTarget) => void }) {
  const { env, multi, find } = useEnv();
  const [projectId, setProjectId] = useState<number | undefined>();
  const [service, setService] = useState<string | undefined>();
  const [onlyBreaking, setOnlyBreaking] = useState(false);
  const [page, setPage] = useState(1);
  const projects = useLoad(() => projectApi.list(), []);
  const services = useLoad(() => serviceApi.list({ projectId, env }), [projectId, env]);
  const list = useLoad(
    () => releaseApi.list({ projectId, env, service, level: onlyBreaking ? 'breaking' : undefined, page, size: SIZE }),
    [projectId, env, service, onlyBreaking, page, version],
  );
  useEffect(() => { setPage(1); }, [env]);

  return (
    <Card size="small">
      <Space wrap style={{ marginBottom: 12 }}>
        <Select
          allowClear
          style={{ width: 180 }}
          aria-label={t('common.project')}
          placeholder={t('release.pickProject')}
          value={projectId}
          onChange={(v) => { setProjectId(v); setService(undefined); setPage(1); }}
          options={(projects.data ?? []).map((p) => ({ value: p.id, label: p.name }))}
        />
        <Select
          allowClear
          showSearch
          style={{ width: 220 }}
          aria-label={t('release.pickService')}
          placeholder={t('release.pickService')}
          value={service}
          onChange={(v) => { setService(v); setPage(1); }}
          options={(services.data ?? []).map((s) => ({ value: s.service, label: s.service }))}
        />
        <Checkbox checked={onlyBreaking} onChange={(e) => { setOnlyBreaking(e.target.checked); setPage(1); }}>{t('release.onlyBreaking')}</Checkbox>
      </Space>
      <Table<ReleaseRecord>
        size="small"
        rowKey="id"
        scroll={{ x: 900 }}
        loading={list.loading}
        dataSource={list.data?.items ?? []}
        locale={{ emptyText: <Empty description={t('release.empty')} /> }}
        rowClassName={(r) => (r.summary.breaking > 0 ? 'row-breaking' : '')}
        pagination={{ current: page, pageSize: SIZE, total: list.data?.total ?? 0, onChange: setPage, showSizeChanger: false, hideOnSinglePage: true }}
        expandable={{ expandedRowRender: (r) => <Detail id={r.id} version={version} /> }}
        columns={[
          { title: t('common.time'), dataIndex: 'at', width: 170, render: fmtTime },
          ...(multi ? [{ title: t('release.env'), dataIndex: 'env', width: 90, render: (k: string) => { const e = find(k); return e ? <EnvTag env={e} /> : k; } }] : []),
          { title: t('release.service'), dataIndex: 'service', width: 180, render: (s: string) => <Link to={`/docs/${encodeURIComponent(s)}`} className="mono">{s}</Link> },
          { title: t('common.project'), dataIndex: 'projectName', width: 120, render: (p: string | null) => p ?? '-' },
          { title: t('release.version'), width: 160, render: (_, r) => versions(r) },
          { title: t('release.changes'), width: 260, render: (_, r) => <SummaryTags summary={r.summary} /> },
          { title: t('common.operation'), width: 100, render: (_, r) => <a onClick={() => onIgnore(r)}>{t('release.ignoreRules')}</a> },
        ]}
      />
    </Card>
  );
}

export default function Releases() {
  const { id } = useParams();
  const [ignoring, setIgnoring] = useState<IgnoreTarget | null>(null);
  // 忽略清单保存后 +1,记录和明细重新拉
  const [version, setVersion] = useState(0);
  return (
    <>
      <PageTitle title={t('release.title')} extra={id ? <Link to="/releases">{t('release.all')}</Link> : undefined} />
      <Typography.Paragraph type="secondary">{t('release.hint')}</Typography.Paragraph>
      {id ? <One id={Number(id)} version={version} onIgnore={setIgnoring} /> : <Timeline version={version} onIgnore={setIgnoring} />}
      <IgnoreModal target={ignoring} onClose={() => setIgnoring(null)} onSaved={() => setVersion((v) => v + 1)} />
    </>
  );
}
