<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
# Set everything to be logged to the console
log4j.rootLogger=TRACE, systemerr<#if job.metadata.any()['rootLoggers']?has_content>, <#list job.metadata.any()['rootLoggers'] as rootLogger>${rootLogger}<#sep>, </#sep></#list></#if>

log4j.appender.systemerr.filter.a=org.apache.log4j.varia.LevelRangeFilter
log4j.appender.systemerr.filter.a.LevelMin=WARN
log4j.appender.systemerr.filter.a.LevelMax=FATAL

log4j.appender.systemerr=org.apache.log4j.ConsoleAppender
log4j.appender.systemerr.target=System.err
log4j.appender.systemerr.layout=org.apache.log4j.PatternLayout
log4j.appender.systemerr.layout.ConversionPattern=%d{yy/MM/dd HH:mm:ss} %p %c{1}: %m%n

# Set the default spark-shell log level to WARN. When running the spark-shell, the
# log level for this class is used to overwrite the root logger's log level, so that
# the user can have different defaults for the shell and regular Spark apps.
log4j.logger.org.apache.spark.repl.Main=WARN

# Settings to quiet third party logs that are too verbose
log4j.logger.org.sparkproject.jetty=WARN
log4j.logger.org.sparkproject.jetty.util.component.AbstractLifeCycle=ERROR
log4j.logger.org.apache.spark.repl.SparkIMain$exprTyper=INFO
log4j.logger.org.apache.spark.repl.SparkILoop$SparkILoopInterpreter=INFO

# Settings for k8s
<#if job.options.loggers?has_content>
<#list job.options.loggers as logger>
${logger}
</#list>
</#if>

# SPARK-9183: Settings to avoid annoying messages when looking up nonexistent UDFs
# in SparkSQL with Hive support
log4j.logger.org.apache.hadoop.hive.metastore.RetryingHMSHandler=FATAL
log4j.logger.org.apache.hadoop.hive.ql.exec.FunctionRegistry=ERROR

# Parquet related logging
log4j.logger.org.apache.parquet.CorruptStatistics=ERROR
log4j.logger.parquet.CorruptStatistics=ERROR
