// 一条发布记录的差异明细:破坏性变更标红,被忽略清单命中的置灰。
import { Space, Table, Tag, Typography } from 'antd';
import { releaseApi } from '@/api/endpoints';
import type { ApiChange, ChangeLevel, ReleaseDetail } from '@/api/types';
import { t, tDyn } from '@/i18n';

export const levelColor: Record<ChangeLevel, string> = { breaking: 'error', warning: 'warning', info: 'default' };

const location = (c: ApiChange) => [c.where ? tDyn('release.where', c.where) : '', c.field ?? ''].filter(Boolean).join(' ');

export default function ReleaseChanges({ release }: { release: ReleaseDetail }) {
  return (
    <Space direction="vertical" style={{ width: '100%' }} data-testid={`release-changes-${release.id}`}>
      <Table<ApiChange & { key: number }>
        size="small"
        pagination={release.changes.length > 50 ? { pageSize: 50, showSizeChanger: false } : false}
        scroll={{ x: 800 }}
        dataSource={release.changes.map((c, key) => ({ ...c, key }))}
        rowClassName={(c) => (c.ignored ? 'row-ignored' : c.level === 'breaking' ? 'row-breaking' : '')}
        expandable={{
          rowExpandable: (c) => !!(c.old || c.new),
          expandedRowRender: (c) => (
            <Space direction="vertical" size={2}>
              <Typography.Text type="secondary">{t('release.oldValue')}:<span className="mono">{c.old ?? '-'}</span></Typography.Text>
              <Typography.Text type="secondary">{t('release.newValue')}:<span className="mono">{c.new ?? '-'}</span></Typography.Text>
            </Space>
          ),
        }}
        columns={[
          {
            title: t('release.level'), dataIndex: 'level', width: 150,
            render: (l: ChangeLevel, c) => (
              <>
                <Tag color={levelColor[l]}>{tDyn('release.level', l)}</Tag>
                {c.ignored && <Tag>{t('release.ignored')}</Tag>}
              </>
            ),
          },
          { title: t('release.endpoint'), dataIndex: 'endpoint', render: (e?: string) => <span className="mono">{e ?? t('release.global')}</span> },
          { title: t('release.location'), width: 220, render: (_, c) => <span className="mono">{location(c)}</span> },
          { title: t('release.message'), dataIndex: 'message', render: (m: string, c) => <>{m}<br /><Typography.Text type="secondary" className="mono" style={{ fontSize: 12 }}>{c.kind}</Typography.Text></> },
        ]}
      />
      <Space size="middle">
        <a href={releaseApi.snapshotUrl(release.id, 'old')}>{t('release.snapshotOld')}</a>
        <a href={releaseApi.snapshotUrl(release.id, 'new')}>{t('release.snapshotNew')}</a>
      </Space>
    </Space>
  );
}
