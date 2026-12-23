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
#!/bin/bash
cd /hadoop/yarn/local/filecache
ln -sf "/hadoop/yarn/local/appcache/container-log4j.properties" "/hadoop/yarn/local/filecache/container-log4j.properties"
ln -sf "/hadoop/yarn/local/appcache/logging.properties" "/hadoop/yarn/local/filecache/logging.properties"
hostname
hostname -f
echo "----------------------------------------------------------------------------------"
echo "* dir $PWD:"
pwd
ls -allR .
<#--cp /usr/local/hadoop/share/hadoop/common/lib/jul-to-slf4j-1.7.25.jar /usr/local/hadoop/share/hadoop/hdfs/jul-to-slf4j-1.7.25.jar-->
rm /usr/local/hadoop/share/hadoop/common/lib/jul-to-slf4j-1.7.25.jar
<#--apt install -y maven-->
<#--mvn dependency:copy -Dartifact=commons-logging:commons-logging:1.1.3 -DoutputDirectory=/usr/local/hadoop/share/hadoop/common/lib/-->
<#--mvn dependency:copy -Dartifact=commons-logging:commons-logging:1.1.3 -DoutputDirectory=/usr/local/hadoop/share/hadoop/hdfs/-->
echo "----------------------------------------------------------------------------------"
echo "* export:"
<#-- SEC-5 (2026-10-06): name and value as ONE inert word (`shq`). -->
<#list env as entry>
printf 'export %s\n' ${shq(entry.name + "=" + entry.value)}
</#list>
<#list env as entry>
export ${shq(entry.name + "=" + entry.value)}
</#list>
echo "----------------------------------------------------------------------------------"
echo "* env:"
env
<#--echo "----------------------------------------------------------------------------------"-->
<#--echo "* /etc/hosts:"-->
<#--cat /etc/hosts-->
<#--echo ""-->
<#--echo "----------------------------------------------------------------------------------"-->
<#--echo "* /etc/nsswitch.conf:"-->
<#--cat /etc/nsswitch.conf-->
<#--echo ""-->
<#--echo "----------------------------------------------------------------------------------"-->
<#--echo "* /etc/resolv.conf:"-->
<#--cat /etc/resolv.conf-->
<#--echo ""-->
<#--echo "----------------------------------------------------------------------------------"-->
<#--echo "* ping application-master:"-->
<#--apt install -y dnsutils-->
<#--nslookup application-master-->
<#--apt install -y iputils-ping-->
<#--ping application-master -c 2-->
<#--echo ""-->
echo "----------------------------------------------------------------------------------"
echo "* dir /usr/local/hadoop:"
ls -all /usr/local/hadoop
echo "----------------------------------------------------------------------------------"
echo "* dir /etc/hadoop/conf:"
ls -all /etc/hadoop/conf
echo "----------------------------------------------------------------------------------"
echo "* cat /hadoop/yarn/local/appcache/tokens-file:"
cat /hadoop/yarn/local/appcache/tokens-file
echo ""
echo "----------------------------------------------------------------------------------"
echo "* cat container-log4j.properties:"
cat container-log4j.properties
echo ""
echo "----------------------------------------------------------------------------------"
echo "* cat logging.properties:"
cat logging.properties
echo ""
echo "----------------------------------------------------------------------------------"
echo "* cat job.xml:"
cat job.xml
echo ""
echo "----------------------------------------------------------------------------------"
echo "* running:"

<#list commands as command>
printf '%s\n' ${shq(command)}
</#list>

<#list commands as command>
${command}
</#list>
