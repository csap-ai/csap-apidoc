import { Tabs, Typography } from 'antd';
import { PageTitle } from '@/components/common';
import { t } from '@/i18n';
import Alerts from './Alerts';
import Overview from './Overview';

export default function Monitor() {
  return (
    <>
      <PageTitle title={t('monitor.title')} />
      <Typography.Paragraph type="secondary">{t('monitor.hint')}</Typography.Paragraph>
      <Tabs
        items={[
          { key: 'overview', label: t('monitor.tab.overview'), children: <Overview /> },
          { key: 'alerts', label: t('monitor.tab.alerts'), children: <Alerts /> },
        ]}
      />
    </>
  );
}
