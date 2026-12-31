// Prepare only the ordinary authorization.permissions.propose change.
// THS approval and publication remain separate, authenticated actions.
import {createHash} from 'node:crypto';

const [tenantId,subjectId,analysisId,validFrom,validUntil]=process.argv.slice(2);
const utc=value=>{
  if (!/^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ$/.test(value) || !Number.isFinite(Date.parse(value))) return false;
  return new Date(value).toISOString()===value.replace('Z','.000Z') && value<'2099-01-01T00:00:00Z';
};
if (process.argv.length!==7 || !tenantId?.trim() || !subjectId?.trim() || !/^[a-f0-9]{64}$/.test(analysisId) ||
    !utc(validFrom) || !utc(validUntil) || validFrom>=validUntil) {
  console.error('Uso: node scripts/csv-discovery-adoption.mjs tenantId subjectId analysisId inizioUTC fineUTC (AAAA-MM-GGThh:mm:ssZ)');
  process.exit(1);
}
const grantId='csv-adopt:'+createHash('sha256').update(JSON.stringify([tenantId,subjectId,analysisId])).digest('hex');
const grant={grantId,capabilityId:'ouf.semantic.discovery.adopt',tenantId,subjectId,validFrom,validUntil,
  constraints:{effect:'ALLOW',resourceType:'semantic.proposalcommand',resourceId:analysisId}};
console.log(JSON.stringify({operation:'UPSERT',grantId,grant,
  reason:'Consentire adozione e rilettura della proposta per la sola analisi CSV indicata.'},null,2));
