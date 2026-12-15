-- LIKE INCLUDING ALL copied the named V49 check into V57. Replace only that
-- copy, atomically. No backfill: null retains precisely the original four rights.
alter table ouf_authorization.analysis_mandate_file_unit
  add column table_discovery_version integer,
  drop constraint analysis_mandate_operations_check,
  add constraint file_mandate_operations_by_version check (
    (table_discovery_version is null and operations = array[
      'semantic.search.batch','semantic.discovery.request',
      'semantic.discovery.status','semantic.discovery.candidates'])
    or (table_discovery_version is not null and table_discovery_version=1
      and unit_ref='table:0' and operations = array[
      'semantic.search.batch','semantic.discovery.request',
      'semantic.discovery.status','semantic.discovery.candidates',
      'semantic.discovery.row-classes','semantic.discovery.assess'])
  );
