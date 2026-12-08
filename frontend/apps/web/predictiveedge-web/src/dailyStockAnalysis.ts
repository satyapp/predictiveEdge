type CategorizedStock = { category: string; symbol: string; addedAt: string };

export const stockKey = (stock: CategorizedStock) => `${stock.category}:${stock.symbol}`;

export function updateDailyAnalysis<Stock extends CategorizedStock>(
  daily: { analyzed: Stock[]; shortlist: Stock[] },
  latest: Stock,
) {
  const key = stockKey(latest);
  return {
    analyzed: [...daily.analyzed.filter(stock => stockKey(stock) !== key), latest],
    shortlist: daily.shortlist.map(stock => stockKey(stock) === key
      ? { ...latest, addedAt: stock.addedAt }
      : stock),
  };
}
