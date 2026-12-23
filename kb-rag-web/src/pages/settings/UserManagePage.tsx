// Author: owlzhangfq@gmail.com
import { useCallback, useEffect, useState } from 'react';
import { AuditOutlined, PlusOutlined, ReloadOutlined } from '@ant-design/icons';
import {
  Button,
  Card,
  Form,
  Input,
  Modal,
  Popconfirm,
  Select,
  Space,
  Table,
  Tag,
  Tooltip,
  Typography,
  message,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import { useNavigate } from 'react-router-dom';
import { listRoles } from '../../api/role';
import { listTenants } from '../../api/tenant';
import {
  assignUserRoles,
  createUser,
  deleteUser,
  getUser,
  listUsers,
  moveUserTenant,
  resetUserPassword,
  updateUser,
  updateUserStatus,
} from '../../api/user';
import type { ListUsersParams } from '../../api/user';
import type { PageResult, RoleSummary, TenantSummary, UserSummary } from '../../api/types';
import { useAuth } from '../../auth/AuthContext';
import { PERMISSIONS } from '../../auth/permissions';
import AccessNavigation from './AccessNavigation';
import LoadFailure from '../../components/LoadFailure';
import PageHeader from '../../components/PageHeader';

const EMPTY_PAGE: PageResult<UserSummary> = { items: [], page: 1, size: 10, total: 0 };

const SOURCE_LABEL: Record<string, string> = { LOCAL: '平台账号', LDAP: '域账号' };

interface UserFormValues {
  username: string;
  display_name?: string;
  email?: string;
  password?: string;
  role_ids?: string[];
}

/**
 * Account administration, the only way an account comes into being besides a first domain login.
 *
 * <p>Two kinds of account share the table and differ in what may be done to them: a domain account has
 * no local password, so the reset action is not offered for one -- its credentials live in the directory
 * and rotating them here would create a second, silently ignored secret. Roles and status are ours to
 * manage either way, which is the point of provisioning domain logins into a local record at all.
 */
export default function UserManagePage() {
  const navigate = useNavigate();
  const { username: signedInAs, can } = useAuth();
  // The tenant column and the move action ride on tenant:manage: the tenant list endpoint answers
  // only that code, so without it the page would render a column it cannot fill.
  const canTenantManage = can(PERMISSIONS.TENANT_MANAGE);
  const [page, setPage] = useState<PageResult<UserSummary>>(EMPTY_PAGE);
  const [loading, setLoading] = useState(false);
  const [loadFailed, setLoadFailed] = useState(false);
  const [params, setParams] = useState<ListUsersParams>({ page: 1, size: 10 });
  const [roles, setRoles] = useState<RoleSummary[]>([]);
  const [tenants, setTenants] = useState<TenantSummary[]>([]);
  const [submitting, setSubmitting] = useState(false);
  const [editing, setEditing] = useState<UserSummary | null>(null);
  const [formOpen, setFormOpen] = useState(false);
  const [rolesTarget, setRolesTarget] = useState<UserSummary | null>(null);
  const [resetTarget, setResetTarget] = useState<UserSummary | null>(null);
  const [moveTarget, setMoveTarget] = useState<UserSummary | null>(null);
  const [userForm] = Form.useForm<UserFormValues>();
  const [rolesForm] = Form.useForm<{ role_ids: string[] }>();
  const [resetForm] = Form.useForm<{ new_password: string }>();
  const [moveForm] = Form.useForm<{ tenant_id: string }>();

  const load = useCallback(async () => {
    setLoading(true);
    try {
      setPage(await listUsers(params));
      setLoadFailed(false);
    } catch {
      // 失败原因由请求层提示；这里只记录状态，已有数据继续保留。
      setLoadFailed(true);
    } finally {
      setLoading(false);
    }
  }, [params]);

  useEffect(() => {
    load();
  }, [load]);

  // Granting a role means picking one from a list, so the catalogue is needed even though this screen
  // does not edit roles. GET /roles admits user:manage for exactly this reason.
  useEffect(() => {
    listRoles().then(setRoles).catch(() => undefined);
  }, []);

  useEffect(() => {
    if (canTenantManage) {
      listTenants().then(setTenants).catch(() => undefined);
    }
  }, [canTenantManage]);

  const roleOptions = roles.map((role) => ({ value: role.role_id, label: `${role.name}（${role.code}）` }));

  // The user row carries the tenant id; the name lives on the tenant list. An id whose tenant has
  // not loaded (or was created since) still shows as the raw id rather than nothing.
  const tenantNameOf = (tenantId: string) =>
    tenants.find((tenant) => tenant.tenant_id === tenantId)?.name ?? tenantId;

  // Only enabled tenants are offered as a destination: moving an account into a disabled tenant
  // would lock it out on its next login.
  const tenantOptions = tenants
    .filter((tenant) => tenant.status === 'ENABLED')
    .map((tenant) => ({ value: tenant.tenant_id, label: `${tenant.name}（${tenant.code}）` }));

  const openCreate = () => {
    setEditing(null);
    userForm.resetFields();
    setFormOpen(true);
  };

  const openEdit = (record: UserSummary) => {
    setEditing(record);
    userForm.setFieldsValue({
      username: record.username,
      display_name: record.display_name ?? undefined,
      email: record.email ?? undefined,
    });
    setFormOpen(true);
  };

  const submitUser = async (values: UserFormValues) => {
    setSubmitting(true);
    try {
      if (editing) {
        await updateUser(editing.user_id, { display_name: values.display_name, email: values.email });
        message.success('账号信息已更新');
      } else {
        await createUser({
          username: values.username,
          display_name: values.display_name,
          email: values.email,
          password: values.password ?? '',
          role_ids: values.role_ids ?? [],
        });
        message.success('账号已创建，首次登录需修改密码');
      }
      setFormOpen(false);
      load();
    } finally {
      setSubmitting(false);
    }
  };

  const openRoles = async (record: UserSummary) => {
    setRolesTarget(record);
    rolesForm.setFieldsValue({ role_ids: record.role_ids ?? [] });
    // The list row carries role names for display but not always their ids; the single read does.
    const detail = await getUser(record.user_id);
    rolesForm.setFieldsValue({ role_ids: detail.role_ids ?? [] });
  };

  const submitRoles = async (values: { role_ids: string[] }) => {
    if (!rolesTarget) {
      return;
    }
    setSubmitting(true);
    try {
      await assignUserRoles(rolesTarget.user_id, values.role_ids ?? []);
      message.success('角色已保存');
      setRolesTarget(null);
      load();
    } finally {
      setSubmitting(false);
    }
  };

  const submitReset = async (values: { new_password: string }) => {
    if (!resetTarget) {
      return;
    }
    setSubmitting(true);
    try {
      await resetUserPassword(resetTarget.user_id, values.new_password);
      message.success('密码已重置，该账号下次登录须自行修改');
      setResetTarget(null);
      resetForm.resetFields();
      load();
    } finally {
      setSubmitting(false);
    }
  };

  const toggleStatus = async (record: UserSummary) => {
    const next = record.status === 'ENABLED' ? 'DISABLED' : 'ENABLED';
    await updateUserStatus(record.user_id, next);
    message.success(next === 'DISABLED' ? '账号已停用，其登录会话同时失效' : '账号已启用');
    load();
  };

  const openMove = (record: UserSummary) => {
    setMoveTarget(record);
    moveForm.setFieldsValue({ tenant_id: record.tenant_id });
  };

  const submitMove = async (values: { tenant_id: string }) => {
    if (!moveTarget) {
      return;
    }
    setSubmitting(true);
    try {
      await moveUserTenant(moveTarget.user_id, values.tenant_id);
      message.success('账号已移至新租户');
      setMoveTarget(null);
      load();
    } finally {
      setSubmitting(false);
    }
  };

  const removeUser = async (record: UserSummary) => {
    await deleteUser(record.user_id);
    message.success('账号已删除');
    load();
  };

  const columns: ColumnsType<UserSummary> = [
    {
      title: '用户名',
      dataIndex: 'username',
      render: (value: string, record) => (
        <Space size={4}>
          <Typography.Text strong>{value}</Typography.Text>
          {record.username === signedInAs && <Tag color="blue">当前登录</Tag>}
        </Space>
      ),
    },
    { title: '姓名', dataIndex: 'display_name', render: (value: string | null) => value || '-' },
    { title: '邮箱', dataIndex: 'email', render: (value: string | null) => value || '-' },
    {
      title: '来源',
      dataIndex: 'source',
      render: (value: string) => SOURCE_LABEL[value] ?? value,
    },
    ...(canTenantManage
      ? ([
          {
            title: '租户',
            dataIndex: 'tenant_id',
            render: (value: string) => <Tag color="geekblue">{tenantNameOf(value)}</Tag>,
          },
        ] as ColumnsType<UserSummary>)
      : []),
    {
      title: '角色',
      dataIndex: 'role_names',
      render: (value: string[] | null) =>
        value && value.length > 0 ? value.map((name) => <Tag key={name}>{name}</Tag>) : '-',
    },
    {
      title: '状态',
      dataIndex: 'status',
      render: (value: string) =>
        value === 'ENABLED' ? <Tag color="green">已启用</Tag> : <Tag color="red">已停用</Tag>,
    },
    { title: '最近登录', dataIndex: 'last_login_at', render: (value: string | null) => value || '从未登录' },
    {
      title: '操作',
      key: 'actions',
      width: 260,
      render: (_, record) => {
        const isSelf = record.username === signedInAs;
        return (
          <Space size={4} wrap>
            <a onClick={() => openEdit(record)}>编辑</a>
            <a onClick={() => openRoles(record)}>角色</a>
            {canTenantManage && !isSelf && <a onClick={() => openMove(record)}>移户</a>}
            {record.source === 'LOCAL' && (
              <a onClick={() => setResetTarget(record)}>重置密码</a>
            )}
            {isSelf ? (
              // Nothing stops an operator from locking themselves out of the console but themselves.
              <Tooltip title="不能停用或删除自己的账号">
                <Typography.Text type="secondary">停用</Typography.Text>
              </Tooltip>
            ) : (
              <>
                <Popconfirm
                  title={record.status === 'ENABLED' ? '确认停用该账号？' : '确认启用该账号？'}
                  description={
                    record.status === 'ENABLED' ? '停用后该账号将被强制下线，无法再登录' : undefined
                  }
                  okText="确定"
                  cancelText="取消"
                  onConfirm={() => toggleStatus(record)}
                >
                  <a>{record.status === 'ENABLED' ? '停用' : '启用'}</a>
                </Popconfirm>
                <Popconfirm
                  title="确认删除该账号？"
                  description="删除后其角色授权一并移除，操作不可恢复"
                  okText="删除"
                  okType="danger"
                  cancelText="取消"
                  onConfirm={() => removeUser(record)}
                >
                  <Typography.Link type="danger">删除</Typography.Link>
                </Popconfirm>
              </>
            )}
          </Space>
        );
      },
    },
  ];

  return (
    <div className="management-page users-page">
      <PageHeader
        eyebrow="IDENTITY & ACCESS"
        title="用户与审核"
        description="管理成员账号、注册申请、角色与租户归属。"
        actions={
        <Space>
          {canTenantManage && (
            <Button icon={<AuditOutlined />} onClick={() => navigate('/users/registration-reviews')}>
              注册审核
            </Button>
          )}
          <Button icon={<ReloadOutlined />} onClick={load}>
            刷新
          </Button>
          <Button type="primary" icon={<PlusOutlined />} onClick={openCreate}>
            新建账号
          </Button>
        </Space>
      }
      />
      <AccessNavigation canReview={canTenantManage} />
      <Card className="management-panel">
      <Space className="management-filter" wrap>
        <Input.Search
          allowClear
          placeholder="用户名 / 姓名 / 邮箱"
          style={{ width: 240 }}
          onSearch={(value) => setParams((prev) => ({ ...prev, keyword: value || undefined, page: 1 }))}
        />
        <Select
          allowClear
          placeholder="状态"
          style={{ width: 120 }}
          options={[
            { value: 'ENABLED', label: '已启用' },
            { value: 'DISABLED', label: '已停用' },
          ]}
          onChange={(value) => setParams((prev) => ({ ...prev, status: value, page: 1 }))}
        />
        <Select
          allowClear
          placeholder="来源"
          style={{ width: 140 }}
          options={[
            { value: 'LOCAL', label: '平台账号' },
            { value: 'LDAP', label: '域账号' },
          ]}
          onChange={(value) => setParams((prev) => ({ ...prev, source: value, page: 1 }))}
        />
      </Space>

      {loadFailed && (
        <LoadFailure subject="账号列表" stale={page.items.length > 0} loading={loading} onRetry={load} />
      )}
      <Table<UserSummary>
        locale={{ emptyText: loadFailed ? '加载失败，请重试' : undefined }}
        className="management-table"
        rowKey="user_id"
        loading={loading}
        columns={columns}
        dataSource={page.items}
        scroll={{ x: 1080 }}
        pagination={{
          current: page.page,
          pageSize: page.size,
          total: page.total,
          showSizeChanger: true,
          showTotal: (total) => `共 ${total} 个账号`,
          onChange: (current, size) => setParams((prev) => ({ ...prev, page: current, size })),
        }}
      />

      <Modal
        open={formOpen}
        title={editing ? `编辑账号 - ${editing.username}` : '新建账号'}
        okText="保存"
        cancelText="取消"
        confirmLoading={submitting}
        onOk={() => userForm.submit()}
        onCancel={() => setFormOpen(false)}
        destroyOnHidden
      >
        <Form<UserFormValues> form={userForm} layout="vertical" onFinish={submitUser} preserve={false}>
          <Form.Item
            name="username"
            label="用户名"
            rules={[{ required: true, message: '请输入用户名' }]}
            extra={editing ? '用户名是账号的登录标识，创建后不可修改' : undefined}
          >
            <Input disabled={!!editing} placeholder="登录用的用户名" />
          </Form.Item>
          <Form.Item name="display_name" label="姓名">
            <Input placeholder="用于界面展示" />
          </Form.Item>
          <Form.Item
            name="email"
            label="邮箱"
            rules={[
              { type: 'email', message: '邮箱格式不正确' },
              { max: 254, message: '邮箱不能超过 254 个字符' },
            ]}
          >
            <Input maxLength={254} placeholder="选填" />
          </Form.Item>
          {!editing && (
            <>
              <Form.Item
                name="password"
                label="初始密码"
                rules={[
                  { required: true, message: '请输入初始密码' },
                  { min: 8, message: '密码至少 8 位' },
                ]}
                extra="该账号首次登录时须自行修改密码"
              >
                <Input.Password placeholder="至少 8 位" />
              </Form.Item>
              <Form.Item
                name="role_ids"
                label="角色"
                rules={[{ required: true, message: '请至少选择一个角色' }]}
                extra="未授予角色的账号登录后看不到任何功能"
              >
                <Select mode="multiple" options={roleOptions} placeholder="可多选" />
              </Form.Item>
            </>
          )}
        </Form>
      </Modal>

      <Modal
        open={!!rolesTarget}
        title={`分配角色 - ${rolesTarget?.username ?? ''}`}
        okText="保存"
        cancelText="取消"
        confirmLoading={submitting}
        onOk={() => rolesForm.submit()}
        onCancel={() => setRolesTarget(null)}
        destroyOnHidden
      >
        <Form form={rolesForm} layout="vertical" onFinish={submitRoles} preserve={false}>
          <Form.Item name="role_ids" label="角色" extra="保存的是完整集合，未勾选的角色将被收回">
            <Select mode="multiple" options={roleOptions} placeholder="可多选" />
          </Form.Item>
        </Form>
      </Modal>

      <Modal
        open={!!resetTarget}
        title={`重置密码 - ${resetTarget?.username ?? ''}`}
        okText="重置"
        cancelText="取消"
        confirmLoading={submitting}
        onOk={() => resetForm.submit()}
        onCancel={() => setResetTarget(null)}
        destroyOnHidden
      >
        <Form form={resetForm} layout="vertical" onFinish={submitReset} preserve={false}>
          <Form.Item
            name="new_password"
            label="新密码"
            rules={[
              { required: true, message: '请输入新密码' },
              { min: 8, message: '密码至少 8 位' },
            ]}
            extra="重置后该账号下次登录会被要求再次修改，此处填写的只是交接口令"
          >
            <Input.Password placeholder="至少 8 位" />
          </Form.Item>
        </Form>
      </Modal>

      <Modal
        open={!!moveTarget}
        title={`移动租户 - ${moveTarget?.username ?? ''}`}
        okText="移动"
        cancelText="取消"
        confirmLoading={submitting}
        onOk={() => moveForm.submit()}
        onCancel={() => setMoveTarget(null)}
        destroyOnHidden
      >
        <Form form={moveForm} layout="vertical" onFinish={submitMove} preserve={false}>
          <Form.Item
            name="tenant_id"
            label="目标租户"
            rules={[{ required: true, message: '请选择目标租户' }]}
            extra="仅移动账号本身：其创建的知识库仍留在原租户，移动后该账号将看不到它们"
          >
            <Select options={tenantOptions} placeholder="选择租户" />
          </Form.Item>
        </Form>
      </Modal>
      </Card>
    </div>
  );
}
