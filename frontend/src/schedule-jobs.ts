import type {ApplicationSchedule, ApplicationScheduleJob} from './admin-api';

/** Typed server descriptors select trusted jobs; the browser never constructs executable targets. */
export function scheduleJobKey(job: ApplicationScheduleJob): string {
  return job.job_key || (job.repository ? `reviews:${job.repository}` : '');
}
export function scheduleJobType(job: ApplicationScheduleJob): string {
  return job.job_type || 'review.native';
}
export function scheduleInput(value: string): Record<string, unknown> | null {
  try {
    if (new TextEncoder().encode(value).length > 4000) return null;
    const parsed: unknown = JSON.parse(value);
    return parsed !== null && typeof parsed === 'object' && !Array.isArray(parsed) ? parsed as Record<string, unknown> : null;
  } catch { return null; }
}
export function storedScheduleInput(schedule: ApplicationSchedule): string {
  return schedule.job_input_json || '{}';
}
