import { memo, useMemo } from 'react';
import type { Message } from '../../types/chat';
import { formatDay } from '../../utils/formatDate';
import { rowFocusClassName } from '../tabbar/rows';
import { Tooltip } from './shared/Tooltip';

const MS_PER_DAY = 86_400_000;
const COMPACT_DAY_LIMIT = 3;
const MAX_GAP_SPAN_DAYS = 14;

interface ActivityDay {
  dayNumber: number;
  date: Date;
  count: number;
  firstPrompt: number | null;
}

function localDayNumber(date: Date): number {
  return Math.floor(Date.UTC(date.getFullYear(), date.getMonth(), date.getDate()) / MS_PER_DAY);
}

function dateFromDayNumber(dayNumber: number): Date {
  const utc = new Date(dayNumber * MS_PER_DAY);
  return new Date(utc.getUTCFullYear(), utc.getUTCMonth(), utc.getUTCDate());
}

function pad2(value: number): string {
  return String(value).padStart(2, '0');
}

function formatAxisDate(day: ActivityDay, todayDayNumber: number): string {
  if (day.dayNumber === todayDayNumber) return 'Today';
  return `${pad2(day.date.getDate())}.${pad2(day.date.getMonth() + 1)}.${day.date.getFullYear()}`;
}

function formatPromptCount(count: number): string {
  return `${count} ${count === 1 ? 'prompt' : 'prompts'}`;
}

function buildActiveDays(prompts: Message[]): {
  byDay: Map<number, ActivityDay>;
  activeDays: ActivityDay[];
  maxCount: number;
} {
  const byDay = new Map<number, ActivityDay>();

  prompts.forEach((prompt, index) => {
    const date = new Date(prompt.timestamp ?? NaN);
    if (Number.isNaN(date.getTime())) return;

    const promptNumber = index + 1;
    const dayNumber = localDayNumber(date);
    const existing = byDay.get(dayNumber);
    if (existing) {
      existing.count++;
    } else {
      byDay.set(dayNumber, {
        dayNumber,
        date,
        count: 1,
        firstPrompt: promptNumber,
      });
    }
  });

  const activeDays = Array.from(byDay.values()).sort((a, b) => a.dayNumber - b.dayNumber);
  const maxCount = Math.max(0, ...activeDays.map((day) => day.count));

  return { byDay, activeDays, maxCount };
}

/** The days shown as bars: short spans include the days without prompts, longer ones only the active days. */
function buildChartDays(byDay: Map<number, ActivityDay>, activeDays: ActivityDay[]): ActivityDay[] {
  const firstDayNumber = activeDays[0].dayNumber;
  const lastDayNumber = activeDays[activeDays.length - 1].dayNumber;
  if (lastDayNumber - firstDayNumber + 1 > MAX_GAP_SPAN_DAYS) return activeDays;

  const days: ActivityDay[] = [];
  for (let dayNumber = firstDayNumber; dayNumber <= lastDayNumber; dayNumber++) {
    days.push(
      byDay.get(dayNumber) ?? {
        dayNumber,
        date: dateFromDayNumber(dayNumber),
        count: 0,
        firstPrompt: null,
      }
    );
  }
  return days;
}

export const ConversationActivity = memo(function ConversationActivity({
  prompts,
  onOpenPrompt,
}: {
  prompts: Message[];
  onOpenPrompt: (promptNumber: number) => void;
}) {
  const { byDay, activeDays, maxCount } = useMemo(() => buildActiveDays(prompts), [prompts]);

  if (activeDays.length < 2) return null;

  const now = new Date();
  const todayDayNumber = localDayNumber(now);

  return (
    <div className="flex shrink-0 flex-col gap-2 rounded-ide border border-border bg-background-secondary px-3 pb-2.5 pt-2 mb-2">
      <div className="flex items-baseline justify-between gap-2 text-foreground-secondary">
        <span>Activity</span>
        <span className="truncate text-xs opacity-80 tabular-nums">
          {formatPromptCount(prompts.length)}
        </span>
      </div>

      {activeDays.length <= COMPACT_DAY_LIMIT ? (
        <div className="flex flex-col gap-0.5">
          {activeDays.map((day) => {
            const widthPercent = Math.max(8, Math.round((day.count / maxCount) * 100));
            const dateLabel = formatAxisDate(day, todayDayNumber);

            return (
              <button
                key={day.dayNumber}
                type="button"
                aria-label={`${dateLabel} · ${formatPromptCount(day.count)}`}
                onClick={() => onOpenPrompt(day.firstPrompt!)}
                className={`group -mx-1 grid w-[calc(100%+0.5rem)] grid-cols-[4.5rem_1fr_1.75rem] items-center gap-2 rounded-[4px] px-1 py-0.5 text-left text-xs tabular-nums transition hover:bg-hover ${rowFocusClassName}`}
              >
                <span className="truncate text-foreground-secondary transition group-hover:text-foreground group-focus-visible:text-foreground">
                  {dateLabel}
                </span>
                <span className="relative block h-[4px] overflow-hidden rounded-full">
                  <span className="absolute inset-0 bg-foreground opacity-15" />
                  <span
                    style={{ width: `${widthPercent}%` }}
                    className="relative block h-full rounded-full bg-foreground-secondary opacity-50 transition group-hover:bg-primary group-hover:opacity-100 group-focus-visible:bg-primary group-focus-visible:opacity-100"
                  />
                </span>
                <span className="text-right text-foreground-secondary transition group-hover:text-foreground group-focus-visible:text-foreground">
                  {day.count}
                </span>
              </button>
            );
          })}
        </div>
      ) : (
        <div className="flex flex-col gap-1">
          <div className="flex overflow-x-auto overflow-y-hidden border-b border-border pb-0.5 [&::-webkit-scrollbar]:!h-[2px] [&::-webkit-scrollbar-thumb]:!border-0">
            {buildChartDays(byDay, activeDays).map((day) => {
              const tooltipText = `${formatDay(day.date, now)} · ${formatPromptCount(day.count)}`;

              return (
                <div key={day.dayNumber} className="h-9 min-w-[4px] flex-1 px-px">
                  <Tooltip variant="minimal" content={tooltipText} className="h-full !w-full">
                    {day.firstPrompt !== null ? (
                      <button
                        type="button"
                        aria-label={tooltipText}
                        onClick={() => onOpenPrompt(day.firstPrompt!)}
                        className={`group flex h-full w-full items-end justify-center rounded-t-[2px] ${rowFocusClassName}`}
                      >
                        <span
                          style={{ height: `${Math.max(12, Math.round((day.count / maxCount) * 100))}%` }}
                          className="min-h-[4px] w-full rounded-t-[2px] bg-foreground-secondary opacity-50 transition group-hover:bg-primary group-hover:opacity-100 group-focus-visible:bg-primary group-focus-visible:opacity-100"
                        />
                      </button>
                    ) : (
                      <div className="flex h-full w-full items-end justify-center">
                        <span className="h-[2px] w-full rounded-[1px] bg-foreground-secondary opacity-20" />
                      </div>
                    )}
                  </Tooltip>
                </div>
              );
            })}
          </div>
          <div className="flex justify-between gap-2 text-xs tabular-nums text-foreground-secondary opacity-80">
            <span>{formatAxisDate(activeDays[0], todayDayNumber)}</span>
            <span>{formatAxisDate(activeDays[activeDays.length - 1], todayDayNumber)}</span>
          </div>
        </div>
      )}
    </div>
  );
});
