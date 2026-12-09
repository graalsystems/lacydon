# SPDX-License-Identifier: Apache-2.0
from dataclasses import dataclass, field

from etl.dag.visitors.enums import Separator
from etl.dag.visitors.utils import StringBuffer, VisitorBuffer


@dataclass
class Buffer(VisitorBuffer):
    modules: StringBuffer = field(
        default_factory=lambda: StringBuffer(
            prefix=[
                "import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;",
                "import org.apache.flink.streaming.api.datastream.DataStream;",
                "import org.apache.flink.api.common.RuntimeExecutionMode;",
                "import org.apache.flink.table.api.EnvironmentSettings;",
                "import org.apache.flink.table.api.TableEnvironment;",
                "import static org.apache.flink.table.api.Expressions.*;",
                "import static org.apache.flink.table.api.DataTypes.*;",
                "import org.apache.flink.table.api.*;",
            ],
            separator=Separator.SIMPLE_CARRIAGE,
            unique=True,
            suffix=Separator.SIMPLE_CARRIAGE,
        ),
        metadata={"filename": "src/main/java/FlinkPipeline.java"},
    )
    main_class: StringBuffer = field(
        default_factory=lambda: StringBuffer(
            prefix=[
                "public class FlinkPipeline {",
            ],
            separator=Separator.CARRIAGE_DOUBLE_TAB,
            unique=True,
        ),
        metadata={"filename": "src/main/java/FlinkPipeline.java"},
    )
    session: StringBuffer = field(
        default_factory=lambda: StringBuffer(
            prefix=[
                Separator.CARRIAGE_DOUBLE_TAB,
                "public static void main(String[] args) throws Exception {",
                "EnvironmentSettings settings = EnvironmentSettings.newInstance().inBatchMode().build();",
                "TableEnvironment tEnv = TableEnvironment.create(settings);",
            ],
            separator=Separator.CARRIAGE_DOUBLE_TAB,
            unique=True,
        ),
        metadata={"filename": "src/main/java/FlinkPipeline.java"},
    )
    config: StringBuffer = field(
        default_factory=lambda: StringBuffer(
            dedent=True,
            prefix=[
                "jobmanager.rpc.address: localhost",
                "jobmanager.rpc.port: 6123",
                "jobmanager.bind-host: 0.0.0.0",
                "jobmanager.memory.process.size: 1600m",
                "taskmanager.bind-host: 0.0.0.0",
                "taskmanager.memory.process.size: 1728m",
                "taskmanager.numberOfTaskSlots: 1",
                "parallelism.default: 1",
                "jobmanager.execution.failover-strategy: region",
                "rest.address: 0.0.0.0",
                "rest.bind-address: 0.0.0",
                "classloader.check-leaked-classloader: false",
            ],
            separator=Separator.SIMPLE_CARRIAGE,
            unique=True,
        ),
        metadata={"filename": "conf/flink-conf.yaml"},
    )
    pom: StringBuffer = field(
        default_factory=lambda: StringBuffer(
            dedent=True,
            unique=True,
            prefix="""
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
                    <modelVersion>4.0.0</modelVersion>

                    <groupId>java</groupId>
                    <artifactId>pipeline</artifactId>
                    <version>1.0-SNAPSHOT</version>

                    <properties>
                        <start-class>FlinkPipeline</start-class>
                        <maven.compiler.source>11</maven.compiler.source>
                        <maven.compiler.target>11</maven.compiler.target>
                        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
                        <scala.version>2.12</scala.version>
                        <spark.version>3.2.1</spark.version>
                        <flink.version>1.17.0</flink.version>
                        <postgresql.version>42.6.0</postgresql.version>
                        <jdbc.version>3.1.0-1.17</jdbc.version>
                    </properties>
                    <dependencies>
                        <dependency>
                            <groupId>org.apache.flink</groupId>
                            <artifactId>flink-java</artifactId>
                            <version>${flink.version}</version>
                            <scope>provided</scope>
                        </dependency>
                        <dependency>
                            <groupId>org.apache.flink</groupId>
                            <artifactId>flink-streaming-java</artifactId>
                            <version>${flink.version}</version>
                            <scope>provided</scope>
                        </dependency>
                        <dependency>
                            <groupId>org.apache.flink</groupId>
                            <artifactId>flink-connector-files</artifactId>
                            <version>${flink.version}</version>
                            <scope>provided</scope>
                        </dependency>
                        <dependency>
                            <groupId>org.apache.flink</groupId>
                            <artifactId>flink-table-api-java</artifactId>
                            <version>${flink.version}</version>
                            <scope>provided</scope>
                        </dependency>
                """,
            suffix="""
                    </dependencies>
                    <build>
                        <plugins>
                            <plugin>
                                <groupId>org.apache.maven.plugins</groupId>
                                <artifactId>maven-shade-plugin</artifactId>
                                <version>3.6.2</version>
                                <executions>
                                    <execution>
                                        <id>anything</id>
                                        <phase>package</phase>
                                        <goals>
                                            <goal>shade</goal>
                                        </goals>
                                        <configuration>
                                            <artifactSet>
                                                <excludes>
                                                    <exclude>com.google.code.findbugs:jsr305</exclude>
                                                </excludes>
                                            </artifactSet>
                                            <filters>
                                                <filter>
                                                    <!-- Do not copy the signatures in the META-INF folder.
                                                    Otherwise, this might cause SecurityExceptions when using the JAR. -->
                                                    <artifact>*:*</artifact>
                                                    <excludes>
                                                        <exclude>module-info.class</exclude>
                                                        <exclude>META-INF/*.SF</exclude>
                                                        <exclude>META-INF/*.DSA</exclude>
                                                        <exclude>META-INF/*.RSA</exclude>
                                                    </excludes>
                                                </filter>
                                            </filters>
                                            <transformers>
                                                <transformer implementation="org.apache.maven.plugins.shade.resource.ManifestResourceTransformer">
                                                    <!-- Replace this with the main class of your job -->
                                                    <mainClass>FlinkPipeline</mainClass>
                                                </transformer>
                                                <transformer implementation="org.apache.maven.plugins.shade.resource.ServicesResourceTransformer"/>
                                            </transformers>
                                        </configuration>
                                    </execution>
                                </executions>
                            </plugin>
                        </plugins>
                    </build>
                </project>""",
        ),
        metadata={"filename": "pom.xml"},
    )
    logic: StringBuffer = field(
        default_factory=lambda: StringBuffer(
            prefix=Separator.DOUBLE_TAB,
            separator=Separator.CARRIAGE_DOUBLE_TAB,
            # suffix="\n\t\tenv.execute();\n\t}\n}",
            suffix="\n\t}\n}",
        ),
        metadata={"filename": "src/main/java/FlinkPipeline.java"},
    )
