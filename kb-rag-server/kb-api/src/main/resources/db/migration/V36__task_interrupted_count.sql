-- 进程异常退出后，补偿扫描会自动续跑未完成的索引任务。若某篇文档本身会拖垮进程（例如解析时内存溢出），
-- 无限续跑就成了反复崩溃，因此记录连续中断次数，超过上限后停止续跑并交给人工处理。
ALTER TABLE t_kb_task
    ADD COLUMN interrupted_count INT NOT NULL DEFAULT 0 COMMENT '连续因进程退出而中断的次数，成功后归零';
