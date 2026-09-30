package com.vanillawhitelist;

/**
 * 传输层抽象。本版只有一种实现：{@link HttpTransport}（HTTP 短请求，无长连接）。
 * 保留接口是为了让模组主逻辑不关心传输细节，也与 WS 版保持同样的结构。
 */
public interface Transport {

	/** 启动传输层（失败时应记录日志而不是抛出到调用方之外） */
	void start() throws Exception;

	/** 停止传输层，并尽快释放资源 */
	void stop();

	/** 推送消息；网站不可达时写入本地队列，等恢复后补发 */
	void push(String json);

	/** 网站是否可达（最近几次上报是否成功） */
	boolean isConnected();
}
