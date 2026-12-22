-- Removes the KSL_DB schema made by KSL_Db.sql: its views, then its tables in dependency order, then the schema.
-- Runs on H2 and Derby (KSLDatabase.dropKSLSchema runs it). PostgreSQL drops the schema with
-- DROP SCHEMA ksl_db CASCADE instead, and SQLite has no schema to drop.

drop view ksl_db.pw_diff_within_rep_view;
drop view ksl_db.exp_stat_rep_view;
drop view ksl_db.within_rep_view;
drop view ksl_db.within_rep_counter_view;
drop view ksl_db.within_rep_response_view;
drop view ksl_db.across_rep_view;
drop view ksl_db.batch_stat_view;
drop view ksl_db.time_series_response_across_rep_view;
drop table ksl_db.time_series_response;
drop table ksl_db.histogram;
drop table ksl_db.frequency;
drop table ksl_db.batch_stat;
drop table ksl_db.within_rep_counter_stat;
drop table ksl_db.across_rep_stat;
drop table ksl_db.within_rep_stat;
drop table ksl_db.control;
drop table ksl_db.rv_parameter;
drop table ksl_db.model_element;
drop table ksl_db.simulation_run;
drop table ksl_db.experiment;
drop schema ksl_db restrict;
