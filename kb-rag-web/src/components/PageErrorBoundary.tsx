// Author: owlzhangfq@gmail.com
import { Component, type ReactNode } from 'react';
import { Button, Result, Space } from 'antd';

interface PageErrorBoundaryProps {
  children: ReactNode;
  /** 变化时清除错误，切换页面后不会继续停在上一页的报错上。 */
  resetKey?: string;
}

interface PageErrorBoundaryState {
  error: unknown;
}

/** 各浏览器对“页面分包下载失败”的描述不同；发版后旧分包被清掉时最常见。 */
const CHUNK_FAILURE = /dynamically imported module|importing a module script failed|unable to preload css/i;

function isChunkFailure(error: unknown): boolean {
  return error instanceof Error && CHUNK_FAILURE.test(error.message);
}

/** 单个页面渲染出错时保留可操作的界面，避免整个控制台变成白屏。 */
export default class PageErrorBoundary extends Component<PageErrorBoundaryProps, PageErrorBoundaryState> {
  state: PageErrorBoundaryState = { error: null };

  static getDerivedStateFromError(error: unknown): PageErrorBoundaryState {
    return { error: error ?? new Error('unknown render failure') };
  }

  componentDidUpdate(previous: PageErrorBoundaryProps) {
    if (this.state.error !== null && previous.resetKey !== this.props.resetKey) this.reset();
  }

  private reset = () => this.setState({ error: null });

  render() {
    const { error } = this.state;
    if (error === null) return this.props.children;
    const chunkFailure = isChunkFailure(error);
    return (
      <div role="alert">
        <Result
          status="error"
          title={chunkFailure ? '页面没有加载完整' : '页面出现异常'}
          subTitle={chunkFailure
            ? '可能是网络中断，或系统刚刚更新。刷新后会加载最新页面。'
            : '其他页面不受影响。可以重试；如果反复出现，请联系管理员。'}
          extra={(
            <Space wrap>
              <Button type="primary" onClick={() => window.location.reload()}>刷新页面</Button>
              {/* 分包失败的结果会被 React.lazy 记住，原地重试不会重新下载，只能刷新。 */}
              {!chunkFailure && <Button onClick={this.reset}>重试</Button>}
            </Space>
          )}
        />
      </div>
    );
  }
}
