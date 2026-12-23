package com.dotran.oms.gateway.logging;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Iterator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.gateway.config.HttpClientProperties;
import org.springframework.core.env.Environment;

import ch.qos.logback.classic.AsyncAppender;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;

/** The logging rules of ADR 0009 / plan 7d: pinned levels, no wiretap or access log, no console write on Netty. */
@SpringBootTest(properties = "logging.level.root=DEBUG")
class LoggingConfigTest {

	@Autowired
	HttpClientProperties httpClient;

	@Autowired
	Environment env;

	@ParameterizedTest
	@ValueSource(strings = {"reactor.netty", "io.netty", "io.lettuce.core",
			"org.springframework.web.reactive.function.client", "org.springframework.web.server.adapter",
			"org.springframework.http.server.reactive",
			"org.springframework.http.codec", "org.springframework.core.codec", "org.springframework.cloud.gateway",
			"org.springframework.session", "org.springframework.security", "org.springframework.web.HttpLogging"})
	void staysAtInfoWhateverTheRootLevel(String logger) {
		assertThat(logger(logger).getLevel()).isEqualTo(Level.INFO);
	}

	@ParameterizedTest
	@ValueSource(strings = {"reactor.netty.http.server.HttpServerOperations", "reactor.netty.channel.FluxReceive",
			"reactor.netty.channel.ChannelOperationsHandler", "reactor.netty.transport.ServerTransport",
			"reactor.netty.transport.TransportConnector"})
	void nettyLoggersThatPrintTheClientsAddressAreOff(String logger) {
		assertThat(logger(logger).getEffectiveLevel()).isEqualTo(Level.OFF);
	}

	@Test
	void noWiretapAndNoAccessLog() {
		assertThat(httpClient.isWiretap()).isFalse();
		assertThat(env.getProperty("spring.cloud.gateway.server.webflux.httpserver.wiretap")).isNull();
		assertThat(System.getProperty("reactor.netty.http.server.accessLogEnabled")).isNull();
	}

	@Test
	void everyLineGoesThroughANonBlockingQueue() {
		assertOneNonBlockingQueue(logger(Logger.ROOT_LOGGER_NAME));
	}

	/** The client's address: in its own appender, and in no other (BR-USR-12). */
	@Test
	void theAuditLogHasAQueueOfItsOwn() {
		Logger audit = logger("oms.gateway.audit");
		assertThat(audit.isAdditive()).isFalse();
		assertThat(audit.getLevel()).isEqualTo(Level.INFO);
		assertOneNonBlockingQueue(audit);
		assertThat(audit.iteratorForAppenders().next().getName()).isEqualTo("AUDIT");
	}

	private static void assertOneNonBlockingQueue(Logger logger) {
		Iterator<Appender<ILoggingEvent>> appenders = logger.iteratorForAppenders();
		Appender<ILoggingEvent> only = appenders.next();
		assertThat(appenders.hasNext()).isFalse();
		assertThat(only).isInstanceOf(AsyncAppender.class);
		assertThat(((AsyncAppender) only).isNeverBlock()).isTrue();
	}

	private static Logger logger(String name) {
		return (Logger) LoggerFactory.getLogger(name);
	}
}
