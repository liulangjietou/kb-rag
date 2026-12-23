// Author: owlzhangfq@gmail.com
import { Alert, Button } from 'antd';

interface LoadFailureProps {
  /** 没加载出来的内容，如「知识库列表」。 */
  subject: string;
  /** 页面上是否还留着上一次成功加载的数据。 */
  stale?: boolean;
  loading?: boolean;
  onRetry: () => void;
}

/** 加载失败要与“确实没有数据”区分开，否则用户会误以为内容被删或没有权限。 */
export default function LoadFailure({ subject, stale = false, loading = false, onRetry }: LoadFailureProps) {
  return (
    <Alert
      type="error"
      showIcon
      style={{ marginBottom: 16 }}
      message={`${subject}加载失败`}
      description={stale ? '下方仍是上一次加载的内容，可能不是最新。' : '这不代表没有数据，请检查网络后重试。'}
      action={<Button size="small" loading={loading} onClick={onRetry}>重试</Button>}
    />
  );
}
