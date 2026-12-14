// 按服务配置的忽略清单,写法与 csap-apidoc-diff 一致。
import { useEffect, useState } from 'react';
import { Input, Modal, Space, Typography } from 'antd';
import { releaseApi } from '@/api/endpoints';
import { useAuth } from '@/auth/AuthContext';
import { canManageProject, isAdmin } from '@/auth/permissions';
import { useLoad } from '@/utils/useLoad';
import { showError } from '@/utils/errors';
import { message } from '@/utils/notify';
import { fmtTime } from '@/utils/format';
import { t } from '@/i18n';

export interface IgnoreTarget {
  service: string;
  projectId: number | null;
}

interface Props {
  target: IgnoreTarget | null;
  onClose: () => void;
  /** 保存后服务端会重算已有记录,页面要重新拉 */
  onSaved: () => void;
}

export default function IgnoreModal({ target, onClose, onSaved }: Props) {
  const { me } = useAuth();
  const [rules, setRules] = useState('');
  const [saving, setSaving] = useState(false);
  const data = useLoad(() => releaseApi.ignore(target!.service), [target?.service], { skip: !target });
  // 未分配项目的服务只有管理员能改
  const editable = !!target && (target.projectId == null ? isAdmin(me) : canManageProject(me, target.projectId));
  const current = data.data && data.data.service === target?.service ? data.data : undefined;

  useEffect(() => { setRules(current?.rules ?? ''); }, [current]);

  const save = async () => {
    if (!target) return;
    setSaving(true);
    try {
      await releaseApi.saveIgnore(target.service, rules);
      message.success(t('common.saved'));
      onSaved();
      onClose();
    } catch (e) {
      showError(e);
    } finally {
      setSaving(false);
    }
  };

  return (
    <Modal
      open={!!target}
      width={640}
      title={target ? t('release.ignoreTitle', { service: target.service }) : ''}
      onCancel={onClose}
      onOk={save}
      confirmLoading={saving}
      okButtonProps={{ disabled: !editable || !current }}
      okText={t('common.save')}
      cancelText={t('common.cancel')}
      destroyOnClose
    >
      <Space direction="vertical" style={{ width: '100%' }}>
        <Typography.Text type="secondary">{t('release.ignoreHint')}</Typography.Text>
        <Input.TextArea
          aria-label={t('release.ignoreRules')}
          className="mono"
          rows={10}
          maxLength={20000}
          readOnly={!editable}
          value={rules}
          onChange={(e) => setRules(e.target.value)}
          placeholder={'*  field.removed  data.legacy*'}
        />
        {!editable && <Typography.Text type="warning">{t('release.ignoreReadOnly')}</Typography.Text>}
        {current?.updatedAt && (
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            {t('release.ignoreUpdated', { user: current.updatedBy ?? '', time: fmtTime(current.updatedAt) })}
          </Typography.Text>
        )}
      </Space>
    </Modal>
  );
}
