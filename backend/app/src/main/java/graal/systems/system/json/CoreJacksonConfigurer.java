package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.databind.cfg.MapperBuilder;
import graal.systems.system.*;
import graal.systems.system.Runtime;
import graal.systems.core.AdminTarget;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Secret;
import graal.systems.core.Target;
import graal.systems.core.json.SharedJacksonConfigurer;

public class CoreJacksonConfigurer {

    public static void configure(MapperBuilder<?, ?> builder) {

        SharedJacksonConfigurer.configure(builder);

        builder.addMixIn(Enrollment.class, EnrollmentMixin.class);
        builder.addMixIn(Device.class, DeviceMixin.class);

        builder.addMixIn(Project.class, ProjectMixin.class);
        builder.addMixIn(Graph.class, GraphMixin.class);
        builder.addMixIn(Workspace.class, WorkspaceMixin.class);
        builder.addMixIn(DataWarehouse.class, DataWarehouseMixin.class);
        builder.addMixIn(DataWarehouseQueryResult.class, DataWarehouseQueryResultMixin.class);
        // Lot L07 (2026-10-10): data connections of a project.
        builder.addMixIn(DataConnection.class, DataConnectionMixin.class);
        builder.addMixIn(ConnectionTestResult.class, ConnectionTestResultMixin.class);
        builder.addMixIn(ConnectionInspection.class, ConnectionInspectionMixin.class);
        // ADR 0109 (2026-11-05): the connections bound to a job.
        builder.addMixIn(graal.systems.system.ConnectionBinding.class, ConnectionBindingMixin.class);
        builder.addMixIn(LineageDataset.class, LineageMixins.DatasetMixin.class);
        builder.addMixIn(LineageGraph.Node.class, LineageMixins.NodeMixin.class);
        builder.addMixIn(LineageGraph.ColumnEdge.class, LineageMixins.ColumnEdgeMixin.class);
        builder.addMixIn(RunQuality.class, LineageMixins.RunQualityMixin.class);
        builder.addMixIn(LowCodePreview.class, LowCodePreviewMixins.PreviewMixin.class);
        builder.addMixIn(LowCodePreviewRequest.class, LowCodePreviewMixins.RequestMixin.class);
        builder.addMixIn(Stream.class, StreamMixin.class);
        builder.addMixIn(Endpoint.class, EndpointMixin.class);
        builder.addMixIn(Uri.class, UriMixin.class);
        builder.addMixIn(GenericUri.class, GenericUriMixin.class);
        builder.addMixIn(S3Uri.class, S3UriMixin.class);
        builder.addMixIn(ManagedS3Uri.class, ManagedS3UriMixin.class);
        builder.addMixIn(AzureUri.class, AzureUriMixin.class);
        builder.addMixIn(GcpUri.class, GcpUriMixin.class);
        builder.registerSubtypes(
                GenericUri.class,
                S3Uri.class,
                AzureUri.class,
                GcpUri.class,
                ManagedS3Uri.class
        );
        builder.addMixIn(Infrastructure.class, InfrastructureMixin.class);
        builder.addMixIn(Secret.class, SecretMixin.class);
        builder.addMixIn(Job.class, JobMixin.class);
        builder.addMixIn(Experiment.class, ExperimentMixin.class);
        builder.addMixIn(ExperimentRun.class, ExperimentRunMixin.class);
        builder.addMixIn(graal.systems.system.Model.class, ModelMixin.class);
        builder.addMixIn(graal.systems.system.ModelVersion.class, ModelVersionMixin.class);
        builder.addMixIn(graal.systems.system.Session.class, SessionMixin.class);
        builder.addMixIn(graal.systems.system.SessionCell.class, SessionCellMixin.class);
        builder.addMixIn(graal.systems.system.SessionResult.class, SessionCellMixin.Result.class);
        builder.addMixIn(JobRun.class, JobRunMixin.class);
        builder.addMixIn(Runtime.class, RuntimeMixin.class);
        builder.addMixIn(RuntimeVersion.class, RuntimeVersionMixin.class);
        builder.addMixIn(Event.class, EventMixin.class);
        builder.addMixIn(TargetInfo.class, TargetInfoMixin.class);
        builder.addMixIn(RunStats.class, JobStatsMixin.class);
        builder.addMixIn(Library.class, LibraryMixin.class);
        builder.addMixIn(PyPiLibrary.class, PyPiLibraryMixin.class);
        builder.addMixIn(MavenLibrary.class, MavenLibraryMixin.class);
        builder.addMixIn(FileLibrary.class, FileLibraryMixin.class);
        builder.addMixIn(CranLibrary.class, CranLibraryMixin.class);
        builder.addMixIn(GitLibrary.class, GitLibraryMixin.class);
        builder.registerSubtypes(
                PyPiLibrary.class,
                MavenLibrary.class,
                FileLibrary.class,
                GitLibrary.class,
                CranLibrary.class
        );

        builder.addMixIn(Workflow.class, WorkflowMixin.class);
        builder.addMixIn(WorkflowRun.class, WorkflowRunMixin.class);

        builder.addMixIn(InstanceType.class, InstanceTypeMixin.class);

        builder.addMixIn(Task.class, TaskMixin.class);
        builder.addMixIn(ScriptTask.class, ScriptTaskMixin.class);
        builder.addMixIn(JobTask.class, JobTaskMixin.class);
        builder.addMixIn(WorkflowTask.class, WorkflowTaskMixin.class);
        builder.addMixIn(ConditionTask.class, ConditionTaskMixin.class);
        builder.addMixIn(EndTask.class, EndTaskMixin.class);
        builder.addMixIn(StartTask.class, StartTaskMixin.class);
        builder.addMixIn(ErrorTask.class, ErrorTaskMixin.class);
        builder.addMixIn(TimeTask.class, TimeTaskMixin.class);
        // ADR 0102 (2026-11-03): the steps executed by graal-api, without a pod.
        builder.addMixIn(graal.systems.system.HttpTask.class, HttpTaskMixin.class);
        builder.addMixIn(graal.systems.system.AgentTask.class, AgentTaskMixin.class);
        builder.addMixIn(graal.systems.system.InferenceTask.class, InferenceTaskMixin.class);
        builder.addMixIn(graal.systems.system.CatalogTask.class, CatalogTaskMixin.class);
        builder.addMixIn(graal.systems.system.WaitTask.class, WaitTaskMixin.class);
        builder.addMixIn(graal.systems.system.ApprovalTask.class, ApprovalTaskMixin.class);
        builder.addMixIn(graal.systems.system.WorkflowInput.class, WorkflowInputMixin.class);
        builder.addMixIn(graal.systems.system.WorkflowRevision.class, WorkflowRevisionMixin.class);
        builder.registerSubtypes(
                graal.systems.system.HttpTask.class,
                graal.systems.system.AgentTask.class,
                graal.systems.system.InferenceTask.class,
                graal.systems.system.CatalogTask.class,
                graal.systems.system.WaitTask.class,
                graal.systems.system.ApprovalTask.class
        );
        builder.registerSubtypes(
                ScriptTask.class,
                JobTask.class,
                WorkflowTask.class,
                ConditionTask.class,
                EndTask.class,
                StartTask.class,
                ErrorTask.class,
                TimeTask.class
        );

        builder.addMixIn(Options.class, OptionsMixin.class);
        builder.addMixIn(HadoopOptions.class, HadoopOptionsMixin.class);
        builder.addMixIn(RuntimeOptions.class, RuntimeOptionsMixin.class);
        builder.addMixIn(SparkOptions.class, SparkOptionsMixin.class);
        builder.addMixIn(PythonOptions.class, PythonOptionsMixin.class);
        builder.addMixIn(KnimeOptions.class, KnimeOptionsMixin.class);
        builder.addMixIn(TensorflowOptions.class, TensorflowOptionsMixin.class);
        builder.addMixIn(PytorchOptions.class, PytorchOptionsMixin.class);
        builder.addMixIn(XgboostOptions.class, XgboostOptionsMixin.class);
        builder.addMixIn(DaskOptions.class, DaskOptionsMixin.class);
        builder.addMixIn(BashOptions.class, BashOptionsMixin.class);
        builder.addMixIn(SASOptions.class, SASOptionsMixin.class);
        builder.addMixIn(DatabaseMigrationOptions.class, DatabaseMigrationOptionsMixin.class);
        builder.addMixIn(MxnetOptions.class, MxnetOptionsMixin.class);
        builder.addMixIn(FlinkOptions.class, FlinkOptionsMixin.class);
        builder.addMixIn(DbtOptions.class, DbtOptionsMixin.class);
        builder.addMixIn(LowCodeOptions.class, LowCodeOptionsMixin.class);
        builder.addMixIn(RayOptions.class, RayOptionsMixin.class);
        builder.addMixIn(DockerOptions.class, DockerOptionsMixin.class);
        // Lot L04 (2026-10-10): the JVM, stream and Hadoop types of register §0.
        builder.addMixIn(JvmOptions.class, JvmOptionsMixin.class);
        builder.addMixIn(SpringBatchOptions.class, SpringBatchOptionsMixin.class);
        builder.addMixIn(SpringCloudDataFlowOptions.class, SpringCloudDataFlowOptionsMixin.class);
        builder.addMixIn(PekkoOptions.class, PekkoOptionsMixin.class);
        builder.addMixIn(ApacheHadoopOptions.class, ApacheHadoopOptionsMixin.class);
        builder.addMixIn(MapReduceOptions.class, MapReduceOptionsMixin.class);
        builder.addMixIn(BeamOptions.class, BeamOptionsMixin.class);
        builder.addMixIn(PulsarJobOptions.class, PulsarJobOptionsMixin.class);
        builder.addMixIn(HiveOptions.class, HiveOptionsMixin.class);
        builder.addMixIn(SqoopOptions.class, SqoopOptionsMixin.class);
        builder.addMixIn(graal.systems.system.NotebookOptions.class, NotebookOptionsMixin.class);
        builder.addMixIn(AirflowOptions.class, AirflowOptionsMixin.class);
        builder.addMixIn(HadoopAssessOptions.class, HadoopAssessOptionsMixin.class);
        // ADR 0110: the dlt type pulled from git.
        builder.addMixIn(graal.systems.system.DltOptions.class, DltOptionsMixin.class);
        // ADR 0118: the dbmate type (SQL migrations pulled from git).
        builder.addMixIn(graal.systems.system.DbmateOptions.class, DbmateOptionsMixin.class);
        builder.addMixIn(HdfsCopyOptions.class, HdfsCopyOptionsMixin.class);
        builder.addMixIn(IcebergMigrationOptions.class, IcebergMigrationOptionsMixin.class);
        builder.addMixIn(graal.systems.system.CompareOptions.class, CompareOptionsMixin.class);
        builder.addMixIn(graal.systems.system.KafkaMirrorOptions.class, KafkaMirrorOptionsMixin.class);
        // ADR 0105, lot H5: the Oozie import (body and report).
        builder.addMixIn(OozieImportRequest.class, OozieImportMixins.Request.class);
        builder.addMixIn(OozieImportReport.class, OozieImportMixins.Report.class);
        builder.addMixIn(OozieImportReport.Imported.class, OozieImportMixins.Imported.class);
        builder.addMixIn(OozieImportReport.Untranslated.class, OozieImportMixins.Untranslated.class);
        builder.addMixIn(SqlOptions.class, SqlOptionsMixin.class);
        builder.registerSubtypes(
                AirflowOptions.class,
                HadoopAssessOptions.class,
                graal.systems.system.DltOptions.class,
                graal.systems.system.DbmateOptions.class,
                HdfsCopyOptions.class,
                IcebergMigrationOptions.class,
                graal.systems.system.CompareOptions.class,
                graal.systems.system.KafkaMirrorOptions.class,
                SqlOptions.class,
                DatabaseMigrationOptions.class,
                SparkOptions.class,
                KnimeOptions.class,
                PythonOptions.class,
                DaskOptions.class,
                BashOptions.class,
                SASOptions.class,
                HadoopOptions.class,
                RuntimeOptions.class,
                TensorflowOptions.class,
                XgboostOptions.class,
                PytorchOptions.class,
                MxnetOptions.class,
                FlinkOptions.class,
                DbtOptions.class,
                LowCodeOptions.class,
                RayOptions.class,
                DockerOptions.class,
                SpringBatchOptions.class,
                SpringCloudDataFlowOptions.class,
                PekkoOptions.class,
                ApacheHadoopOptions.class,
                MapReduceOptions.class,
                BeamOptions.class,
                PulsarJobOptions.class,
                HiveOptions.class,
                SqoopOptions.class,
                graal.systems.system.NotebookOptions.class
        );

        builder.addMixIn(StreamOptions.class, StreamOptionsMixin.class);
        builder.addMixIn(KafkaOptions.class, KafkaOptionsMixin.class);
        builder.addMixIn(graal.systems.system.PulsarOptions.class, PulsarOptionsMixin.class);
        builder.addMixIn(graal.systems.system.ManagedStreamOptions.class, ManagedStreamOptionsMixin.class);
        // ADR 0105, lot H10: a connected external Kafka, concrete subtype of ExternalStreamOptions.
        builder.addMixIn(graal.systems.system.ExternalKafkaOptions.class, ExternalKafkaOptionsMixin.class);
        builder.registerSubtypes(
                KafkaOptions.class,
                graal.systems.system.PulsarOptions.class,
                graal.systems.system.ExternalKafkaOptions.class
        );

        builder.addMixIn(DataWarehouseOptions.class, DataWarehouseOptionsMixin.class);
        builder.addMixIn(ExternalDataWarehouseOptions.class, ExternalDataWarehouseOptionsMixin.class);
        builder.addMixIn(graal.systems.system.ManagedDataWarehouseOptions.class, ManagedDataWarehouseOptionsMixin.class);
        builder.addMixIn(TrinoOptions.class, TrinoOptionsMixin.class);
        builder.addMixIn(graal.systems.system.HiveCatalog.class, HiveCatalogMixin.class);
        builder.addMixIn(SnowflakeOptions.class, SnowflakeOptionsMixin.class);
        builder.addMixIn(SynapseOptions.class, SynapseOptionsMixin.class);
        builder.addMixIn(OracleOptions.class, OracleOptionsMixin.class);
        builder.addMixIn(PostgreSQLOptions.class, PostgreSQLOptionsMixin.class);
        builder.addMixIn(graal.systems.system.AdoptOptions.class, AdoptOptionsMixin.class);
        builder.addMixIn(MySQLOptions.class, MySQLOptionsMixin.class);
        builder.addMixIn(MariaDBOptions.class, MariaDBOptionsMixin.class);
        builder.addMixIn(SqlServerOptions.class, SqlServerOptionsMixin.class);
        builder.addMixIn(StarburstOptions.class, StarburstOptionsMixin.class);
        // DB2 is in the contract (`db2` in the discriminator of DataWarehouseOptions) and its mixin
        // existed, but the type was not registered: `POST /datawarehouses` of type db2 came out
        // as a 400 deserialization error instead of the 501 "driver missing" (2026-09-30).
        builder.addMixIn(DB2Options.class, DB2OptionsMixin.class);
        builder.addMixIn(graal.systems.system.ModuleOptions.class, ModuleOptionsMixin.class);
        builder.registerSubtypes(
                graal.systems.system.ModuleOptions.class,
                DB2Options.class,
                TrinoOptions.class,
                SnowflakeOptions.class,
                SynapseOptions.class,
                OracleOptions.class,
                PostgreSQLOptions.class,
                MySQLOptions.class,
                MariaDBOptions.class,
                SqlServerOptions.class,
                StarburstOptions.class
        );

        // ADR 0120 (2026-11-14): the non-SQL managed data stores, options discriminated by `engine`.
        builder.addMixIn(DataStore.class, DataStoreMixins.DataStoreMixin.class);
        builder.addMixIn(DataStoreReplication.class, DataStoreMixins.ReplicationMixin.class);
        builder.addMixIn(DataStoreEndpoint.class, DataStoreMixins.EndpointMixin.class);
        builder.addMixIn(DataStoreOptions.class, DataStoreMixins.OptionsMixin.class);
        builder.addMixIn(QdrantDataStoreOptions.class, DataStoreMixins.QdrantOptionsMixin.class);
        builder.addMixIn(OpenSearchDataStoreOptions.class, DataStoreMixins.OpenSearchOptionsMixin.class);
        builder.addMixIn(Neo4jDataStoreOptions.class, DataStoreMixins.Neo4jOptionsMixin.class);
        builder.addMixIn(MilvusDataStoreOptions.class, DataStoreMixins.MilvusOptionsMixin.class);
        builder.addMixIn(EcphoriaDataStoreOptions.class, DataStoreMixins.EcphoriaOptionsMixin.class);
        builder.addMixIn(EcphoriaDataStoreOptions.Embedding.class, DataStoreMixins.EcphoriaEmbeddingMixin.class);
        builder.addMixIn(EcphoriaDataStoreOptions.ClientKey.class, DataStoreMixins.EcphoriaClientKeyMixin.class);
        builder.addMixIn(EcphoriaDataStoreOptions.ExternalClient.class, DataStoreMixins.EcphoriaExternalClientMixin.class);
        builder.registerSubtypes(QdrantDataStoreOptions.class, OpenSearchDataStoreOptions.class, Neo4jDataStoreOptions.class,
                MilvusDataStoreOptions.class, EcphoriaDataStoreOptions.class);
        builder.addMixIn(DataStoreEnginePolicy.class, DataStoreMixins.EnginePolicyMixin.class);
        builder.addMixIn(DataStoreEnginePolicy.Capability.class, DataStoreMixins.CapabilityMixin.class);
        builder.addMixIn(DataStoreInspection.class, DataStoreMixins.InspectionMixin.class);

        builder.addMixIn(Notifications.class, NotificationsMixin.class);
        builder.addMixIn(Notification.class, NotificationMixin.class);
        builder.addMixIn(WebHookNotification.class, WebHookNotificationMixin.class);
        builder.addMixIn(MailNotification.class, MailNotificationMixin.class);
        builder.addMixIn(EventHubNotification.class, EventHubNotificationMixin.class);
        builder.addMixIn(TeamsNotification.class, TeamsNotificationMixin.class);
        builder.addMixIn(Sla.class, SlaMixin.class);
        builder.addMixIn(graal.systems.system.RunReport.class, RunReportMixins.RunReportMixin.class);
        builder.addMixIn(graal.systems.system.RunReport.Invocation.class, RunReportMixins.InvocationMixin.class);
        builder.addMixIn(graal.systems.system.RunReport.Step.class, RunReportMixins.StepMixin.class);
        builder.addMixIn(AiNotification.class, AiNotificationMixin.class);
        builder.addMixIn(NotificationDelivery.class, NotificationDeliveryMixin.class);
        builder.registerSubtypes(
                MailNotification.class,
                WebHookNotification.class,
                EventHubNotification.class,
                TeamsNotification.class,
                AiNotification.class
        );

        builder.addMixIn(Schedule.class, ScheduleMixin.class);
        builder.addMixIn(CronSchedule.class, CronScheduleMixin.class);
        builder.addMixIn(RunOnceSchedule.class, RunOnceScheduleMixin.class);
        builder.registerSubtypes(CronSchedule.class, RunOnceSchedule.class);

        builder.addMixIn(Target.class, TargetMixin.class);
        builder.addMixIn(KubernetesTarget.class, KubernetesTargetMixin.class);
        builder.addMixIn(AdminTarget.class, AdminTargetMixin.class);
        builder.registerSubtypes(KubernetesTarget.class, AdminTarget.class);

        builder.addMixIn(Bucket.class, BucketMixin.class);
        builder.addMixIn(graal.systems.system.Backfill.class, BackfillMixin.class);
        builder.addMixIn(graal.systems.system.Trigger.class, TriggerMixin.class);


    }
}
