function zeroBasedInterval(field: string) {
  if (field === '*') return 1;
  const match = /^(?:0|\*)\/([1-9]\d?)$/.exec(field);
  const step = Number(match?.[1]);
  return step <= 59 ? step : undefined;
}

function frequency(step: number, unit: string) {
  return step === 1 ? `每${unit}执行` : `每 ${step} ${unit}执行`;
}

/** 仅转换能完整描述的 Quartz 周期；受日期或年份限制的表达式保留原文。 */
export function cronSummary(value?: null | string): string {
  if (!value?.trim()) return '未配置调度周期';
  const fields = value.trim().split(/\s+/);
  const [second = '', minute = '', hour = '', day, month, week, year] = fields;
  const everyDay =
    (day === '*' && week === '?') || (day === '?' && week === '*');
  if (
    !everyDay ||
    month !== '*' ||
    fields.length > 7 ||
    (year && year !== '*')
  ) {
    return value;
  }

  const fixedMinute = /^[0-5]?\d$/.test(minute);
  if (hour === '*') {
    const seconds = zeroBasedInterval(second);
    if (seconds && (minute === '*' || fixedMinute)) {
      const detail = frequency(seconds, '秒');
      if (fixedMinute) return `每小时的第 ${Number(minute)} 分钟内，${detail}`;
      // Quartz 在分钟边界重置步长，例如 0/7 在第 56 秒后于下一分钟第 0 秒触发。
      return 60 % seconds === 0 ? detail : `每分钟从第 0 秒起，${detail}`;
    }
    if (second === '0') {
      const minutes = zeroBasedInterval(minute);
      if (minutes) {
        const detail = frequency(minutes, '分钟');
        return 60 % minutes === 0 ? detail : `每小时从第 0 分钟起，${detail}`;
      }
      if (minute === '0') return '每小时执行';
    }
  }
  if (second === '0' && fixedMinute && /^(?:[01]?\d|2[0-3])$/.test(hour)) {
    return `每天 ${hour.padStart(2, '0')}:${minute.padStart(2, '0')} 执行`;
  }
  return value;
}
