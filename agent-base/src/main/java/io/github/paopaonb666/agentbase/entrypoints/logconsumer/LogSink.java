package io.github.paopaonb666.agentbase.entrypoints.logconsumer;

import java.io.IOException;
import java.util.List;

/** 落盘接口：一批要么全部写成功，要么抛异常。 */
public interface LogSink {

    void write(List<String> lines) throws IOException;
}
