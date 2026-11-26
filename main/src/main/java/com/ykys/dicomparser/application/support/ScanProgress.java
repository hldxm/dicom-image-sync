package com.ykys.dicomparser.application.support;

import org.springframework.stereotype.Component;

@Component
public class ScanProgress {

    /** 进展信号：一次触碰＝一个明确的推进事实（如一个目录列举完成） */
    public interface Signal {
        void touch();
    }

    private final ThreadLocal<Signal> bound = new ThreadLocal<>();

    /** 扫描发起线程绑定本线程信号；null 等价解绑（无心跳） */
    public void bind(Signal signal) {
        if (signal == null) {
            bound.remove();
        } else {
            bound.set(signal);
        }
    }

    /** 解绑本线程信号（扫描调用收尾必经） */
    public void unbind() {
        bound.remove();
    }

    /** 适配器侧触碰：本线程无绑定时空操作（下载/单层列举等无心跳调用面） */
    public void touch() {
        Signal signal = bound.get();
        if (signal != null) {
            signal.touch();
        }
    }
}
