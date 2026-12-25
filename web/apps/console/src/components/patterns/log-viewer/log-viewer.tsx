// SPDX-License-Identifier: Apache-2.0
import { useVirtualizer } from '@tanstack/react-virtual';
import {
  ArrowDownIcon,
  ArrowDownToLineIcon,
  ChevronDownIcon,
  ChevronUpIcon,
  DownloadIcon,
  SearchIcon,
  WrapTextIcon,
} from 'lucide-react';
import {
  useCallback,
  useDeferredValue,
  useEffect,
  useMemo,
  useRef,
  useState,
  type KeyboardEvent,
} from 'react';
import { useTranslation } from 'react-i18next';
import { Button } from '@/components/ui/button';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select';
import { Toggle } from '@/components/ui/toggle';
import { Tooltip, TooltipContent, TooltipTrigger } from '@/components/ui/tooltip';
import { formatNumber } from '@/lib/format';
import { cn } from '@/lib/utils';
import { ansiClassName, parseAnsi, stripAnsi, type AnsiSegment, type AnsiStyle } from './ansi';
import { findMatches, splitByMatches, type LogMatch } from './search';

/** `source`: origin pod or container (runs with several members); `level`: the server's one, if it gives it. */
export type LogLine = { ts: string; text: string; source?: string; level?: string };

type ParsedLine = {
  plain: string;
  segments: AnsiSegment[];
  level: 'error' | 'warn' | null;
  source: string | undefined;
  ts: string;
};

const ROW_HEIGHT = 20;
const ALL_SOURCES = '__all__';

function parseLine(line: LogLine, state: AnsiStyle): { parsed: ParsedLine; state: AnsiStyle } {
  const ansi = parseAnsi(line.text, state);
  const plain = stripAnsi(line.text);
  const declared = line.level?.toLowerCase();
  const level =
    declared === 'error' || declared === 'warn'
      ? declared
      : /\b(ERROR|FATAL|Traceback)\b/.test(plain)
        ? 'error'
        : /\bWARN(ING)?\b/.test(plain)
          ? 'warn'
          : null;
  return {
    parsed: { plain, segments: ansi.segments, level, source: line.source, ts: line.ts },
    state: ansi.state,
  };
}

/**
 * Incremental parsing: a followed log only gets longer, and its lines keep their identity
 * from one render to the next. Each parsed line is retained with the ANSI state that follows it AND the line
 * that preceded it: as long as the chain is the same, nothing is parsed again. Before, each batch of lines
 * parsed the whole log again (ANSI, levels).
 */
const PARSED = new WeakMap<
  LogLine,
  { previous: LogLine | undefined; parsed: ParsedLine; state: AnsiStyle }
>();

function parseLines(lines: readonly LogLine[]): ParsedLine[] {
  let state: AnsiStyle = {};
  let previous: LogLine | undefined;
  return lines.map((line) => {
    const hit = PARSED.get(line);
    if (hit && hit.previous === previous) {
      state = hit.state;
      previous = line;
      return hit.parsed;
    }
    const next = parseLine(line, state);
    PARSED.set(line, { previous, parsed: next.parsed, state: next.state });
    state = next.state;
    previous = line;
    return next.parsed;
  });
}

/**
 * LogViewer pattern: virtualized (@tanstack/react-virtual), ANSI colors through tokens, tail follow,
 * search with navigation (Enter / Shift+Enter), filter by source when the log has several
 * (Spark, Flink members, init containers). `onDownload`: the full log comes from the server;
 * otherwise, the loaded lines.
 */
export function LogViewer({
  lines,
  live = false,
  defaultFollow = true,
  onDownload,
  notice,
  className,
}: {
  lines: readonly LogLine[];
  live?: boolean;
  defaultFollow?: boolean;
  onDownload?: () => void;
  /** A status line above the log (lines scrolled off screen, log re-read…). */
  notice?: string | undefined;
  className?: string;
}) {
  const { t, i18n } = useTranslation();
  const scrollRef = useRef<HTMLDivElement>(null);
  const [query, setQuery] = useState('');
  const deferredQuery = useDeferredValue(query);
  const [current, setCurrent] = useState(0);
  const [wrap, setWrap] = useState(false);
  const [follow, setFollow] = useState(defaultFollow);
  const [unfollowedAt, setUnfollowedAt] = useState<number | null>(null);

  const [source, setSource] = useState(ALL_SOURCES);

  const all = useMemo(() => parseLines(lines), [lines]);
  const sources = useMemo(() => {
    const seen = new Set<string>();
    for (const line of all) if (line.source) seen.add(line.source);
    return [...seen].sort();
  }, [all]);
  const parsed = useMemo(
    () => (source === ALL_SOURCES ? all : all.filter((line) => line.source === source)),
    [all, source],
  );
  const plainLines = useMemo(() => parsed.map((line) => line.plain), [parsed]);
  const matches = useMemo(() => findMatches(plainLines, deferredQuery), [plainLines, deferredQuery]);
  const activeMatch: LogMatch | undefined = matches[Math.min(current, Math.max(matches.length - 1, 0))];
  const matchesByLine = useMemo(() => {
    const map = new Map<number, { start: number; end: number; current: boolean }[]>();
    matches.forEach((match, index) => {
      const list = map.get(match.line) ?? [];
      list.push({ start: match.start, end: match.end, current: index === current });
      map.set(match.line, list);
    });
    return map;
  }, [matches, current]);

  const virtualizer = useVirtualizer({
    count: parsed.length,
    getScrollElement: () => scrollRef.current,
    estimateSize: () => ROW_HEIGHT,
    overscan: 24,
  });

  // Tail follow: sticks to the bottom while `follow` is active.
  useEffect(() => {
    if (follow && parsed.length > 0) virtualizer.scrollToIndex(parsed.length - 1, { align: 'end' });
  }, [follow, parsed.length, virtualizer]);

  // Go to the active match.
  useEffect(() => {
    if (!activeMatch) return;
    virtualizer.scrollToIndex(activeMatch.line, { align: 'center' });
  }, [activeMatch, virtualizer]);

  const pauseFollow = useCallback(() => {
    setFollow(false);
    setUnfollowedAt((at) => at ?? parsed.length);
  }, [parsed.length]);

  const resumeFollow = useCallback(() => {
    setFollow(true);
    setUnfollowedAt(null);
  }, []);

  const onScroll = () => {
    const el = scrollRef.current;
    if (!el || !follow) return;
    const atBottom = el.scrollTop + el.clientHeight >= el.scrollHeight - ROW_HEIGHT * 2;
    if (!atBottom) pauseFollow();
  };

  const goTo = (delta: number) => {
    if (matches.length === 0) return;
    pauseFollow();
    setCurrent((index) => (index + delta + matches.length) % matches.length);
  };

  const onSearchKey = (event: KeyboardEvent<HTMLInputElement>) => {
    if (event.key === 'Enter') {
      event.preventDefault();
      goTo(event.shiftKey ? -1 : 1);
    } else if (event.key === 'Escape') {
      setQuery('');
    }
  };

  const download = () => {
    if (onDownload) {
      onDownload();
      return;
    }
    const blob = new Blob([plainLines.join('\n')], { type: 'text/plain;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const anchor = document.createElement('a');
    anchor.href = url;
    anchor.download = 'run.log';
    anchor.click();
    URL.revokeObjectURL(url);
  };

  const newLines = unfollowedAt === null ? 0 : Math.max(parsed.length - unfollowedAt, 0);
  const locale = i18n.language;

  return (
    <div className={cn('flex min-h-0 flex-col overflow-hidden rounded-xl border bg-background', className)}>
      {/* Two rows when the panel is narrow (a phone, or beside the sidebar), and icons alone on a phone: no
          control leaves it. */}
      <div className="@container flex min-h-11 shrink-0 flex-wrap items-center gap-1.5 border-b bg-surface-1 px-2 py-1.5">
        <div className="flex max-w-full min-w-0 items-center gap-1.5">
          <div className="relative w-72 min-w-0">
            <SearchIcon
              className="pointer-events-none absolute top-1/2 left-2.5 size-3.5 -translate-y-1/2 text-muted-foreground"
              aria-hidden
            />
            <input
              value={query}
              onChange={(event) => {
                setQuery(event.target.value);
                setCurrent(0);
              }}
              onKeyDown={onSearchKey}
              placeholder={t('logs.search')}
              aria-label={t('logs.search')}
              className="h-7 w-full rounded-lg border border-input bg-background pr-16 pl-8 text-xs text-foreground outline-none placeholder:text-subtle-foreground focus-visible:border-ring focus-visible:ring-3 focus-visible:ring-ring/25"
            />
            {query && (
              <span className="absolute top-1/2 right-2 -translate-y-1/2 font-mono text-2xs text-muted-foreground tabular-nums">
                {matches.length === 0
                  ? t('logs.noMatch')
                  : t('logs.matches', { current: current + 1, total: formatNumber(matches.length, locale) })}
              </span>
            )}
          </div>
          <Tooltip>
            <TooltipTrigger asChild>
              <Button variant="ghost" size="icon-sm" onClick={() => goTo(-1)} disabled={matches.length === 0}>
                <ChevronUpIcon />
                <span className="sr-only">{t('logs.previousMatch')}</span>
              </Button>
            </TooltipTrigger>
            <TooltipContent>{t('logs.previousMatch')}</TooltipContent>
          </Tooltip>
          <Tooltip>
            <TooltipTrigger asChild>
              <Button variant="ghost" size="icon-sm" onClick={() => goTo(1)} disabled={matches.length === 0}>
                <ChevronDownIcon />
                <span className="sr-only">{t('logs.nextMatch')}</span>
              </Button>
            </TooltipTrigger>
            <TooltipContent>{t('logs.nextMatch')}</TooltipContent>
          </Tooltip>
        </div>

        <div className="ml-auto flex flex-wrap items-center justify-end gap-1.5">
          {sources.length > 1 && (
            <Select
              value={source}
              onValueChange={(value) => {
                setSource(value);
                setCurrent(0);
              }}
            >
              <SelectTrigger size="sm" className="h-7 max-w-48" aria-label={t('logs.source')}>
                <SelectValue />
              </SelectTrigger>
              <SelectContent>
                <SelectItem value={ALL_SOURCES}>{t('logs.allSources', { count: sources.length })}</SelectItem>
                {sources.map((name) => (
                  <SelectItem key={name} value={name}>
                    {name}
                  </SelectItem>
                ))}
              </SelectContent>
            </Select>
          )}
          <span className="mr-1 font-mono text-2xs text-muted-foreground tabular-nums">
            {t('logs.lines', { count: parsed.length })}
          </span>
          <Toggle size="sm" pressed={wrap} onPressedChange={setWrap} aria-label={t('logs.wrap')}>
            <WrapTextIcon />
            <span className="@max-md:sr-only">{t('logs.wrap')}</span>
          </Toggle>
          <Toggle
            size="sm"
            pressed={follow}
            onPressedChange={(pressed) => (pressed ? resumeFollow() : pauseFollow())}
            aria-label={t('logs.follow')}
          >
            <ArrowDownToLineIcon />
            <span className="@max-md:sr-only">{t('logs.follow')}</span>
            {live && follow && (
              <span className="relative ml-0.5 inline-flex size-1.5 rounded-full bg-info" aria-hidden>
                <span className="absolute inset-0 animate-pulse-dot rounded-full bg-info motion-reduce:hidden" />
              </span>
            )}
          </Toggle>
          <Tooltip>
            <TooltipTrigger asChild>
              <Button variant="ghost" size="icon-sm" onClick={download}>
                <DownloadIcon />
                <span className="sr-only">{t('logs.download')}</span>
              </Button>
            </TooltipTrigger>
            <TooltipContent>{t('logs.download')}</TooltipContent>
          </Tooltip>
        </div>
      </div>

      {notice && (
        <p className="shrink-0 border-b bg-surface-1 px-3 py-1 text-2xs text-muted-foreground">{notice}</p>
      )}

      <div className="relative min-h-0 flex-1">
        <div
          ref={scrollRef}
          onScroll={onScroll}
          onWheel={(event) => event.deltaY < 0 && follow && pauseFollow()}
          className="absolute inset-0 overflow-auto py-1.5 font-mono text-xs"
          role="log"
          aria-label={t('logs.region')}
          aria-live="off"
          // eslint-disable-next-line jsx-a11y/no-noninteractive-tabindex -- scrollable area accessible by keyboard
          tabIndex={0}
        >
          <div className="relative w-full" style={{ height: virtualizer.getTotalSize() }}>
            {virtualizer.getVirtualItems().map((item) => {
              const line = parsed[item.index];
              if (!line) return null;
              const ranges = matchesByLine.get(item.index) ?? [];
              let offset = 0;
              return (
                <div
                  key={item.key}
                  data-index={item.index}
                  ref={wrap ? virtualizer.measureElement : undefined}
                  className={cn(
                    'absolute top-0 left-0 flex w-full items-start px-3 leading-5 hover:bg-surface-2/60',
                    !wrap && 'h-5',
                    line.level === 'error' && 'bg-danger-subtle',
                    line.level === 'warn' && 'bg-warning-subtle/60',
                    activeMatch?.line === item.index && 'bg-signal-subtle',
                  )}
                  style={{ transform: `translateY(${item.start}px)` }}
                >
                  <span className="w-12 shrink-0 pr-4 text-right text-muted-foreground/70 tabular-nums select-none">
                    {item.index + 1}
                  </span>
                  <span className="w-24 shrink-0 text-muted-foreground tabular-nums select-none">
                    {line.ts}
                  </span>
                  {sources.length > 1 && source === ALL_SOURCES && (
                    <span
                      className="w-28 shrink-0 truncate pr-3 text-muted-foreground select-none"
                      title={line.source}
                    >
                      {line.source}
                    </span>
                  )}
                  <span
                    className={cn(
                      'min-w-0 flex-1 text-foreground',
                      wrap ? 'break-all whitespace-pre-wrap' : 'whitespace-pre',
                    )}
                  >
                    {line.segments.map((segment, segmentIndex) => {
                      const pieces = ranges.length > 0 ? splitByMatches(segment.text, offset, ranges) : null;
                      offset += segment.text.length;
                      const className = ansiClassName(segment.style);
                      if (!pieces) {
                        return (
                          <span key={segmentIndex} className={className}>
                            {segment.text}
                          </span>
                        );
                      }
                      return (
                        <span key={segmentIndex} className={className}>
                          {pieces.map((piece) =>
                            piece.match === 'none' ? (
                              piece.text
                            ) : (
                              <mark
                                key={piece.start}
                                className={cn(
                                  'rounded-xs text-foreground',
                                  piece.match === 'current'
                                    ? 'bg-signal text-signal-foreground'
                                    : 'bg-signal/30',
                                )}
                              >
                                {piece.text}
                              </mark>
                            ),
                          )}
                        </span>
                      );
                    })}
                  </span>
                </div>
              );
            })}
          </div>
        </div>

        {!follow && newLines > 0 && (
          <Button
            size="sm"
            variant="secondary"
            onClick={resumeFollow}
            className="absolute bottom-3 left-1/2 -translate-x-1/2 shadow-md"
          >
            <ArrowDownIcon />
            {t('logs.newLines', { count: newLines })}
          </Button>
        )}
      </div>
    </div>
  );
}
