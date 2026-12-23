// Author: owlzhangfq@gmail.com
import { useCallback, useEffect, useMemo, useState } from 'react';
import { PlusOutlined, ReloadOutlined } from '@ant-design/icons';
import {
  Alert,
  Button,
  Card,
  Checkbox,
  Divider,
  Drawer,
  Form,
  Input,
  Popconfirm,
  Radio,
  Select,
  Space,
  Table,
  Tag,
  Tooltip,
  Typography,
  message,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import { listKnowledgeBases } from '../../api/kb';
import { createRole, deleteRole, listPermissionCatalogue, listRoleAppOptions, listRoles, updateRole } from '../../api/role';
import { listTenants } from '../../api/tenant';
import type { KnowledgeBase, PermissionCatalogueItem, RoleAppOption, RoleSummary, TenantSummary } from '../../api/types';
import { useAuth } from '../../auth/AuthContext';
import { PERMISSIONS } from '../../auth/permissions';
import LoadFailure from '../../components/LoadFailure';
import PageHeader from '../../components/PageHeader';

interface RoleFormValues {
  code: string;
  name: string;
  description?: string;
  kb_scope_all: boolean;
  kb_ids?: string[];
  permission_codes?: string[];
  app_scope_all: boolean;
  app_ids?: string[];
}

/**
 * Role editing: what a role may do, and which knowledge bases it may do it to.
 *
 * <p>The two halves are not interchangeable. Permission codes decide which screens and endpoints answer
 * at all; the data scope decides which knowledge bases those endpoints will admit, and it also trims what
 * retrieval returns. A role granted kb:read over two bases out of twenty is not a role that can read
 * twenty bases carefully -- the other eighteen do not exist as far as it is concerned.
 *
 * <p>Built-in roles are editable in their grants but keep their code and cannot be deleted: seeds,
 * upgrade scripts and the first-login provisioning path all name them by code.
 */
export default function RoleManagePage() {
  const { can } = useAuth();
  // 租户列跟着 tenant:manage 走：租户行过滤只对持有该权限的平台运维放行 t_kb_role，
  // 也只有这类账号会在列表里同时看到多个租户的内置角色，其他人看到的本就只有自己租户那一份。
  const canTenantManage = can(PERMISSIONS.TENANT_MANAGE);
  const [roles, setRoles] = useState<RoleSummary[]>([]);
  const [catalogue, setCatalogue] = useState<PermissionCatalogueItem[]>([]);
  const [kbs, setKbs] = useState<KnowledgeBase[]>([]);
  const [tenants, setTenants] = useState<TenantSummary[]>([]);
  const [loading, setLoading] = useState(false);
  const [loadFailed, setLoadFailed] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [editing, setEditing] = useState<RoleSummary | null>(null);
  const [scopeAll, setScopeAll] = useState(true);
  const [appScopeAll, setAppScopeAll] = useState(false);
  const [apps, setApps] = useState<RoleAppOption[]>([]);
  const [appsLoading, setAppsLoading] = useState(false);
  const [appsError, setAppsError] = useState(false);
  const [appsRetry, setAppsRetry] = useState(0);
  // 每次打开抽屉自增，作为表单的 key，强制重建一份干净的表单实例，见 formInitialValues 的说明。
  const [formSeq, setFormSeq] = useState(0);
  const [form] = Form.useForm<RoleFormValues>();

  useEffect(() => {
    if (!drawerOpen) return;
    let active = true;
    setAppsLoading(true);
    setAppsError(false);
    setApps([]);
    listRoleAppOptions(editing?.role_id)
      .then((items) => { if (active) setApps(items); })
      .catch(() => { if (active) setAppsError(true); })
      .finally(() => { if (active) setAppsLoading(false); });
    return () => { active = false; };
  }, [drawerOpen, editing?.role_id, formSeq, appsRetry]);

  const load = useCallback(async () => {
    setLoading(true);
    try {
      setRoles(await listRoles());
      setLoadFailed(false);
    } catch {
      // 失败原因由请求层提示；这里只记录状态，已有数据继续保留。
      setLoadFailed(true);
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    load();
  }, [load]);

  useEffect(() => {
    listPermissionCatalogue().then(setCatalogue).catch(() => undefined);
    // Scoped roles pick from the bases that exist; an operator who cannot read any of them cannot
    // meaningfully scope a role either, so an empty list here simply leaves only "全部知识库".
    listKnowledgeBases().then(setKbs).catch(() => undefined);
  }, []);

  useEffect(() => {
    if (canTenantManage) {
      listTenants().then(setTenants).catch(() => undefined);
    }
  }, [canTenantManage]);

  // The catalogue arrives flat and already ordered; grouping keeps that order inside each module.
  const modules = useMemo(() => {
    const grouped = new Map<string, { moduleName: string; items: PermissionCatalogueItem[] }>();
    for (const item of catalogue) {
      const bucket = grouped.get(item.module);
      if (bucket) {
        bucket.items.push(item);
      } else {
        grouped.set(item.module, { moduleName: item.module_name, items: [item] });
      }
    }
    return [...grouped.values()];
  }, [catalogue]);

  const kbOptions = kbs.map((kb) => ({ value: kb.kb_id, label: kb.name }));

  // 角色行只带租户 id，租户名在租户列表里；租户还没加载完（或角色属于新建的租户）时退回显示原始 id。
  const tenantNameOf = (tenantId: string) =>
    tenants.find((tenant) => tenant.tenant_id === tenantId)?.name ?? tenantId;

  /**
   * 抽屉里表单的初值。回填必须走 initialValues 而不是打开前调 form.setFieldsValue：
   * openEdit 执行的那一刻抽屉还没渲染，useForm 实例没有连上任何 Form 元素，那次赋值会被 antd
   * 直接丢弃，编辑态于是变成一张空表单——名称、说明、数据范围和已授权限全都不回显。
   */
  const formInitialValues = useMemo<RoleFormValues>(
    () =>
      editing
        ? {
            code: editing.code,
            name: editing.name,
            description: editing.description ?? undefined,
            kb_scope_all: editing.kb_scope_all,
            kb_ids: editing.kb_ids ?? [],
            permission_codes: editing.permission_codes ?? [],
            app_scope_all: editing.app_scope_all ?? false,
            app_ids: editing.app_ids ?? [],
          }
        : { code: '', name: '', kb_scope_all: true, kb_ids: [], permission_codes: [],
            app_scope_all: false, app_ids: [] },
    [editing],
  );

  const openCreate = () => {
    setEditing(null);
    setScopeAll(true);
    setAppScopeAll(false);
    setAppsLoading(true);
    setFormSeq((seq) => seq + 1);
    setDrawerOpen(true);
  };

  const openEdit = (record: RoleSummary) => {
    setEditing(record);
    setScopeAll(record.kb_scope_all);
    setAppScopeAll(record.app_scope_all ?? false);
    setAppsLoading(true);
    setFormSeq((seq) => seq + 1);
    setDrawerOpen(true);
  };

  const submit = async (values: RoleFormValues) => {
    if (submitting || appsLoading || appsError) return;
    setSubmitting(true);
    try {
      const payload = {
        name: values.name,
        description: values.description,
        kb_scope_all: values.kb_scope_all,
        // A scope of "all" carries no id list: keeping one would quietly resurrect the old selection
        // the next time somebody narrowed the role back down.
        kb_ids: values.kb_scope_all ? [] : values.kb_ids ?? [],
        permission_codes: values.permission_codes ?? [],
        app_scope_all: values.app_scope_all,
        app_ids: values.app_scope_all ? [] : values.app_ids ?? [],
      };
      if (editing) {
        await updateRole(editing.role_id, payload);
        message.success('角色已更新');
      } else {
        await createRole({ ...payload, code: values.code });
        message.success('角色已创建');
      }
      setDrawerOpen(false);
      load();
    } catch {
      // 请求层已展示错误；保留当前表单和选择，供用户检查后重试。
    } finally {
      setSubmitting(false);
    }
  };

  const removeRole = async (record: RoleSummary) => {
    await deleteRole(record.role_id);
    message.success('角色已删除');
    load();
  };

  const columns: ColumnsType<RoleSummary> = [
    {
      title: '角色',
      dataIndex: 'name',
      render: (value: string, record) => (
        <Space size={4}>
          <Typography.Text strong>{value}</Typography.Text>
          {record.builtin && <Tag color="blue">内置</Tag>}
        </Space>
      ),
    },
    { title: '编码', dataIndex: 'code' },
    // 内置角色每个租户各有一份，编码与名称都相同：没有这一列，平台运维看到的就是一张"重复"的表。
    ...(canTenantManage
      ? ([
          {
            title: '所属租户',
            dataIndex: 'tenant_id',
            render: (value: string) => <Tag color="geekblue">{tenantNameOf(value)}</Tag>,
          },
        ] as ColumnsType<RoleSummary>)
      : []),
    { title: '说明', dataIndex: 'description', render: (value: string | null) => value || '-' },
    {
      title: '数据范围',
      key: 'scope',
      render: (_, record) =>
        record.kb_scope_all ? (
          <Tag color="gold">全部知识库</Tag>
        ) : (
          <Typography.Text>{`指定 ${record.kb_ids?.length ?? 0} 个知识库`}</Typography.Text>
        ),
    },
    {
      title: '应用使用范围',
      key: 'app_scope',
      render: (_, record) => !record.permission_codes?.includes('app:use')
        ? <Typography.Text type="secondary">未授予使用权限</Typography.Text>
        : record.app_scope_all ? <Tag color="blue">本租户全部应用</Tag>
          : <Typography.Text>{record.app_ids?.length ? `指定 ${record.app_ids.length} 个应用` : '尚未选择应用'}</Typography.Text>,
    },
    {
      title: '权限数',
      key: 'permissions',
      render: (_, record) => `${record.permission_codes?.length ?? 0} 项`,
    },
    {
      title: '操作',
      key: 'actions',
      width: 140,
      render: (_, record) => (
        <Space size={8}>
          <Button type="link" size="small" onClick={() => openEdit(record)}>编辑权限</Button>
          {record.builtin ? (
            <Tooltip title="内置角色不可删除">
              <Typography.Text type="secondary">删除</Typography.Text>
            </Tooltip>
          ) : (
            <Popconfirm
              title="确认删除该角色？"
              description="仍有账号持有该角色时将被拒绝，请先调整账号授权"
              okText="删除"
              okType="danger"
              cancelText="取消"
              onConfirm={() => removeRole(record)}
            >
              <Button type="link" size="small" danger>删除</Button>
            </Popconfirm>
          )}
        </Space>
      ),
    },
  ];

  return (
    <div className="management-page roles-page">
      <PageHeader
        eyebrow="ROLE GOVERNANCE"
        title="角色与权限"
        description="分别设置功能权限、知识库范围和应用使用范围，明确每个角色可访问的内容。"
        actions={
        <Space>
          <Button icon={<ReloadOutlined />} onClick={load}>
            刷新
          </Button>
          <Button type="primary" icon={<PlusOutlined />} onClick={openCreate}>
            新建角色
          </Button>
        </Space>
      }
      />
      <Card className="management-panel">
      {loadFailed && (
        <LoadFailure subject="角色列表" stale={roles.length > 0} loading={loading} onRetry={load} />
      )}
      <Table<RoleSummary>
        locale={{ emptyText: loadFailed ? '加载失败，请重试' : undefined }}
        className="management-table"
        rowKey="role_id"
        loading={loading}
        columns={columns}
        dataSource={roles}
        pagination={false}
        scroll={{ x: 1120 }}
      />

      <Drawer
        open={drawerOpen}
        width={720}
        title={editing ? `编辑角色 - ${editing.name}` : '新建角色'}
        onClose={() => { if (!submitting) setDrawerOpen(false); }}
        closable={!submitting}
        keyboard={!submitting}
        maskClosable={!submitting}
        destroyOnHidden
        extra={
          <Space>
            <Button disabled={submitting} onClick={() => setDrawerOpen(false)}>取消</Button>
            <Button type="primary" loading={submitting} disabled={appsLoading || appsError} onClick={() => form.submit()}>
              保存
            </Button>
          </Space>
        }
      >
        {/* key 随每次打开自增，保证 Form 组件重新挂载——rc-field-form 只在挂载那一次把 initialValues
            写进 store（`setInitialValues(values, !mountRef.current)`），沿用同一个组件实例时它只更新
            引用。destroyOnHidden 通常也能触发重挂载，但要等关闭动画跑完，抽屉被快速关掉再打开就赶不上。
            下面的 preserve={false} 是同一件事的另一半，不能单独删：卸载时它把这些字段记进
            prevWithoutPreserves，重挂载时才会被强制取 initialValues，否则 merge 里残留的旧值会赢。 */}
        <Form<RoleFormValues>
          key={formSeq}
          form={form}
          layout="vertical"
          onFinish={submit}
          initialValues={formInitialValues}
          preserve={false}
          disabled={submitting}
        >
          <Form.Item
            name="code"
            label="角色编码"
            rules={[
              { required: true, message: '请输入角色编码' },
              { pattern: /^[A-Z][A-Z0-9_]*$/, message: '仅支持大写字母、数字与下划线，且以字母开头' },
            ]}
            extra={editing ? '角色编码是脚本与初始化数据引用它的标识，创建后不可修改' : undefined}
          >
            <Input disabled={!!editing} placeholder="如 KB_EDITOR" />
          </Form.Item>
          <Form.Item name="name" label="角色名称" rules={[{ required: true, message: '请输入角色名称' }]}>
            <Input placeholder="如 知识库编辑" />
          </Form.Item>
          <Form.Item name="description" label="说明">
            <Input.TextArea rows={2} placeholder="选填，用于说明该角色的适用场景" />
          </Form.Item>

          <Divider orientation="left" plain>
            数据范围
          </Divider>
          <Form.Item name="kb_scope_all" label="可访问的知识库">
            <Radio.Group onChange={(e) => setScopeAll(e.target.value as boolean)}>
              <Radio value={true}>全部知识库（含此后新建的）</Radio>
              <Radio value={false}>指定知识库</Radio>
            </Radio.Group>
          </Form.Item>
          {!scopeAll && (
            <Form.Item
              name="kb_ids"
              label="指定知识库"
              rules={[{ required: true, message: '请至少选择一个知识库' }]}
              extra="未选中的知识库对该角色不存在：既打不开，检索结果里也不会出现"
            >
              <Select mode="multiple" options={kbOptions} placeholder="可多选" />
            </Form.Item>
          )}

          <Divider orientation="left" plain>
            应用使用范围
          </Divider>
          <Typography.Paragraph type="secondary">
            同时授予“使用已发布的应用”权限后生效；应用只可使用本租户内、已发布且知识库范围允许的版本。
          </Typography.Paragraph>
          {appsError && <Alert type="error" showIcon message="应用列表加载失败，已保留当前授权选择"
            action={<Button size="small" onClick={() => setAppsRetry((value) => value + 1)}>重试加载</Button>}
            style={{ marginBottom: 16 }} />}
          <Form.Item name="app_scope_all" label="可使用的应用">
            <Radio.Group onChange={(event) => setAppScopeAll(event.target.value as boolean)}>
              <Space direction="vertical">
                <Radio value={false}>指定应用（未选择时不可使用任何应用）</Radio>
                <Radio value={true}>本租户全部应用（含此后新建的）</Radio>
              </Space>
            </Radio.Group>
          </Form.Item>
          {!appScopeAll && <Form.Item name="app_ids" label="指定应用"
            extra="可以留空。授权应用不包含编辑、发布和调试权限。">
            <Select mode="multiple" loading={appsLoading} disabled={submitting || appsLoading || appsError}
              options={apps.map((app) => ({ value: app.app_id, label: app.name }))}
              optionFilterProp="label" placeholder="搜索并选择应用" notFoundContent={appsLoading ? '加载中…' : '暂无可选应用'} />
          </Form.Item>}

          <Divider orientation="left" plain>
            功能权限
          </Divider>
          <Form.Item name="permission_codes" noStyle>
            <Checkbox.Group className="permission-groups">
              {modules.map((group) => (
                <div key={group.moduleName} className="permission-group">
                  <Typography.Text type="secondary" className="permission-group__title">
                    {group.moduleName}
                  </Typography.Text>
                  <Space size={[16, 8]} wrap>
                    {group.items.map((item) => (
                      <Checkbox key={item.code} value={item.code}>
                        <Tooltip title={item.code}>{item.name}</Tooltip>
                      </Checkbox>
                    ))}
                  </Space>
                </div>
              ))}
            </Checkbox.Group>
          </Form.Item>
        </Form>
      </Drawer>
      </Card>
    </div>
  );
}
