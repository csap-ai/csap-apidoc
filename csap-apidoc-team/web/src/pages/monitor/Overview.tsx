// 接口监控概览(team-1.6 §4.7):汇总、趋势图、接口明细(慢接口排行)。
import { useMemo, useState } from 'react';
import { useSearchParams } from 'react-router-dom';
import dayjs from 'dayjs';
import { Button, Card, Col, Empty, Row, Segmented, Select, Space, Statistic, Table, Tag, Typography } from 'antd';
import { metricsApi, projectApi, serviceApi } from '@/api/endpoints';
import type { MetricEndpoint, MetricPoint, MetricsData } from '@/api/types';
import { useEnv } from '@/env/EnvContext';
import { useLoad } from '@/utils/useLoad';
import { t } from '@/i18n';
import LineChart, { fmtNum } from './LineChart';

const HOUR = 3_600_000;
const RANGES = { '1h': HOUR, '6h': 6 * HOUR, '24h': 24 * HOUR, '7d': 168 * HOUR, '30d': 720 * HOUR, '90d': 2160 * HOUR };
type Range = keyof typeof RANGES;

/** 把没有请求的时间段补上:请求数记 0,耗时和错误率留空(图上断开) */
export function fillSeries(d: MetricsData): { times: number[]; points: (MetricPoint | undefined)[] } {
  const step = d.stepMillis;
  const byAt = new Map(d.series.map((p) => [p.at, p]));
  const times: number[] = [];
  for (let at = Math.ceil(d.from / step) * step; at + step <= d.to; at += step) times.push(at);
  return { times, points: times.map((at) => byAt.get(at)) };
}

export default function Overview() {
  const { env } = useEnv();
  const [sp] = useSearchParams();
  const [range, setRange] = useState<Range>('1h');
  const [projectId, setProjectId] = useState<number | undefined>();
  const [service, setService] = useState<string | undefined>(sp.get('service') ?? undefined);
  const [endpoint, setEndpoint] = useState<MetricEndpoint | null>(null);
  const [refresh, setRefresh] = useState(0);

  const projects = useLoad(() => projectApi.list(), []);
  const services = useLoad(() => serviceApi.list({ projectId, env }), [projectId, env]);
  const all = useLoad(() => {
    const to = Date.now();
    return metricsApi.query({ env, projectId, service, from: to - RANGES[range], to });
  }, [env, projectId, service, range, refresh]);
  const one = useLoad(() => {
    const to = Date.now();
    return metricsApi.query({ env, service: endpoint!.service, method: endpoint!.method, path: endpoint!.path, from: to - RANGES[range], to });
  }, [env, endpoint, range, refresh], { skip: !endpoint });

  // 选中接口时,指标和趋势看它自己的;明细表一直是全部接口
  const shown = endpoint ? one.data : all.data;
  const { times, points } = useMemo(() => (shown ? fillSeries(shown) : { times: [], points: [] }), [shown]);
  const formatTime = (at: number) => dayjs(at).format(RANGES[range] <= 24 * HOUR ? 'HH:mm' : 'MM-DD HH:mm');
  const total = shown?.total;
  const reset = () => setEndpoint(null);

  const tiles = [
    { title: t('monitor.count'), value: total ? total.count.toLocaleString() : '-' },
    { title: t('monitor.errorRate'), value: total?.count ? `${fmtNum(total.errorRate)}%` : '-' },
    { title: t('monitor.s4xx'), value: total ? total.s4xx.toLocaleString() : '-' },
    { title: 'P95 (ms)', value: total?.count ? fmtNum(total.p95Ms) : '-' },
    { title: 'P99 (ms)', value: total?.count ? fmtNum(total.p99Ms) : '-' },
  ];

  const column = (title: string, key: keyof MetricEndpoint, width = 90) => ({
    title, dataIndex: key, width, align: 'right' as const,
    sorter: (a: MetricEndpoint, b: MetricEndpoint) => (a[key] as number) - (b[key] as number),
    render: (v: number) => fmtNum(v),
  });

  return (
    <Space direction="vertical" size="middle" style={{ width: '100%' }}>
      <Space wrap>
        <Segmented<Range> value={range} onChange={setRange} options={(Object.keys(RANGES) as Range[]).map((k) => ({ value: k, label: t(`monitor.range.${k}` as const) }))} />
        <Select allowClear style={{ width: 180 }} aria-label={t('common.project')} placeholder={t('monitor.pickProject')} value={projectId}
          onChange={(v) => { setProjectId(v); setService(undefined); reset(); }} options={(projects.data ?? []).map((p) => ({ value: p.id, label: p.name }))} />
        <Select allowClear showSearch style={{ width: 220 }} aria-label={t('common.service')} placeholder={t('monitor.pickService')} value={service}
          onChange={(v) => { setService(v); reset(); }} options={(services.data ?? []).map((s) => ({ value: s.service, label: s.service }))} />
        <Button onClick={() => setRefresh((n) => n + 1)}>{t('common.refresh')}</Button>
        {endpoint && <Tag closable color="processing" onClose={reset}>{t('monitor.viewing', { name: `${endpoint.service} ${endpoint.method} ${endpoint.path}` })}</Tag>}
      </Space>

      <Row gutter={[12, 12]}>
        {tiles.map((s) => (
          <Col key={s.title} flex="1 1 150px">
            <Card size="small" data-testid={`stat-${s.title}`}><Statistic title={s.title} value={s.value} groupSeparator="" /></Card>
          </Col>
        ))}
      </Row>

      {total?.count ? (
        <>
          <Row gutter={[12, 12]}>
            <Col xs={24} xl={8}><Card size="small"><LineChart title={t('monitor.chart.count')} times={times} formatTime={formatTime} series={[{ name: t('monitor.count'), values: points.map((p) => p?.count ?? 0) }]} /></Card></Col>
            <Col xs={24} xl={8}><Card size="small"><LineChart title={t('monitor.chart.error')} times={times} formatTime={formatTime} series={[{ name: t('monitor.errorRate'), values: points.map((p) => p?.errorRate ?? null) }]} /></Card></Col>
            <Col xs={24} xl={8}><Card size="small"><LineChart title={t('monitor.chart.latency')} times={times} formatTime={formatTime} series={[{ name: 'P95', values: points.map((p) => p?.p95Ms ?? null) }, { name: 'P99', values: points.map((p) => p?.p99Ms ?? null) }]} /></Card></Col>
          </Row>
          <details>
            <summary>{t('monitor.table')}</summary>
            <Table<MetricPoint> size="small" rowKey="at" dataSource={shown?.series ?? []} pagination={{ pageSize: 20, hideOnSinglePage: true }} scroll={{ x: 600 }}
              columns={[
                { title: t('common.time'), dataIndex: 'at', render: (at: number) => dayjs(at).format('MM-DD HH:mm') },
                { title: t('monitor.count'), dataIndex: 'count', align: 'right' },
                { title: t('monitor.errorRate'), dataIndex: 'errorRate', align: 'right' },
                { title: 'P95', dataIndex: 'p95Ms', align: 'right' },
                { title: 'P99', dataIndex: 'p99Ms', align: 'right' },
              ]} />
          </details>
        </>
      ) : (
        !all.loading && !one.loading && <Card size="small"><Empty description={t('monitor.noData')} /></Card>
      )}

      <Card size="small" title={t('monitor.endpoints')} extra={<Typography.Text type="secondary">{t('monitor.endpointsHint')}</Typography.Text>}>
        <Table<MetricEndpoint>
          size="small"
          rowKey={(r) => `${r.service} ${r.method} ${r.path}`}
          loading={all.loading}
          scroll={{ x: 900 }}
          dataSource={all.data?.endpoints ?? []}
          pagination={{ pageSize: 20, hideOnSinglePage: true, showSizeChanger: false }}
          locale={{ emptyText: <Empty description={t('monitor.noData')} /> }}
          columns={[
            { title: t('monitor.endpoint'), render: (_, r) => <a className="mono" onClick={() => setEndpoint(r)}>{r.method} {r.path}</a> },
            { title: t('common.service'), dataIndex: 'service', width: 160 },
            column(t('monitor.count'), 'count'),
            column(t('monitor.errorRate'), 'errorRate', 120),
            column(t('monitor.s4xx'), 's4xx', 70),
            column(t('monitor.avg'), 'avgMs'),
            { ...column('P95', 'p95Ms'), defaultSortOrder: 'descend' as const },
            column('P99', 'p99Ms'),
            column(t('monitor.max'), 'maxMs'),
          ]}
        />
      </Card>
    </Space>
  );
}
