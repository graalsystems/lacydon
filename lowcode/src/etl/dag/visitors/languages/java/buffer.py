# SPDX-License-Identifier: Apache-2.0
from dataclasses import dataclass, field

from etl.dag.visitors.enums import Separator
from etl.dag.visitors.utils import StringBuffer, VisitorBuffer


@dataclass
class Buffer(VisitorBuffer):
    modules: StringBuffer = field(
        default_factory=lambda: StringBuffer(
            prefix=[
                "import org.apache.spark.SparkConf;",
                "import org.apache.spark.sql.SparkSession;",
            ],
            separator=Separator.SIMPLE_CARRIAGE,
            unique=True,
        ),
        metadata={"filename": "src/main/java/SparkPipeline.java"},
    )
    session: StringBuffer = field(
        default_factory=lambda: StringBuffer(
            prefix=[
                "public class SparkPipeline {"
                "\n\tpublic static void main(String[] args) {",
                "\n\t\tSparkConf conf = new SparkConf();",
                '\n\t\tif (!conf.contains("spark.master")) conf.setMaster("local[*]");'
                '\n\t\tconf.setAppName("Java Spark SQL basic Pipeline");',
            ],
            suffix="\n\t\tSparkSession spark = SparkSession.builder().config(conf).getOrCreate();",
            separator=Separator.CARRIAGE_DOUBLE_TAB,
            unique=True,
        ),
        metadata={"filename": "src/main/java/SparkPipeline.java"},
    )
    pom: StringBuffer = field(
        default_factory=lambda: StringBuffer(
            dedent=True,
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
                        <start-class>SparkPipeline</start-class>
                        <maven.compiler.source>11</maven.compiler.source>
                        <maven.compiler.target>11</maven.compiler.target>
                        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
                        <scala.version>2.12</scala.version>
                        <spark.version>3.3.1</spark.version>
                    </properties>
                    <dependencies>
                        <dependency>
                            <groupId>org.apache.spark</groupId>
                            <artifactId>spark-core_${scala.version}</artifactId>
                            <version>${spark.version}</version>
                            <scope>provided</scope>
                        </dependency>
                        <dependency>
                            <groupId>org.apache.spark</groupId>
                            <artifactId>spark-sql_${scala.version}</artifactId>
                            <version>${spark.version}</version>
                            <scope>provided</scope>
                        </dependency>
                """,
            suffix="""
                </dependencies>
                <dependencyManagement>
                    <dependencies>
                        <dependency>
                            <groupId>com.fasterxml.jackson.core</groupId>
                            <artifactId>jackson-core</artifactId>
                            <version>2.13.4</version>
                        </dependency>
                        <dependency>
                            <groupId>com.fasterxml.jackson.core</groupId>
                            <artifactId>jackson-databind</artifactId>
                            <version>2.13.4</version>
                        </dependency>
                    </dependencies>
                </dependencyManagement>
                    <build>
                        <plugins>
                            <plugin>
                                <groupId>org.apache.maven.plugins</groupId>
                                <artifactId>maven-jar-plugin</artifactId>
                                <version>3.3.0</version>
                                <configuration>
                                    <archive>
                                        <manifest>
                                            <addClasspath>true</addClasspath>
                                            <classpathPrefix>lib/</classpathPrefix>
                                            <mainClass>SparkPipeline</mainClass>
                                        </manifest>
                                    </archive>
                                </configuration>
                            </plugin>
                            <plugin>
                                <groupId>org.apache.maven.plugins</groupId>
                                <artifactId>maven-shade-plugin</artifactId>
                                <executions>
                                    <execution>
                                        <id>anything</id>
                                        <phase>package</phase>
                                        <goals>
                                            <goal>shade</goal>
                                        </goals>
                                    </execution>
                                </executions>
                            </plugin>
                        </plugins>
                    </build>
                </project>
                """,
        ),
        metadata={"filename": "pom.xml"},
    )
    logic: StringBuffer = field(
        default_factory=lambda: StringBuffer(
            prefix=Separator.DOUBLE_TAB,
            separator=Separator.CARRIAGE_DOUBLE_TAB,
            suffix="\n\t}\n}",
        ),
        metadata={"filename": "src/main/java/SparkPipeline.java"},
    )
