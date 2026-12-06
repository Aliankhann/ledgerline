import { useEffect, useRef, useState } from "react";
import { errorText, fetchJson, fetchYear } from "./api";
import type { ApiRefusal, BookView, YearView } from "./api";

export type TaxpayerData = {
  book: BookView | null;
  bookError: string | null;
  years: number[];
  year: number | null;
  setYear: (y: number) => void;
  yearView: YearView | null;
  refusal: ApiRefusal | null;
  yearError: string | null;
};

/** Everything the summary bar and the tabs read for one taxpayer; reloads when the taxpayer or year changes,
 * and re-reads in place (keeping what is on screen) when reloadKey changes. */
export function useTaxpayerData(taxpayer: string, reloadKey: number): TaxpayerData {
  const [book, setBook] = useState<BookView | null>(null);
  const [bookError, setBookError] = useState<string | null>(null);
  const [years, setYears] = useState<number[]>([]);
  const [year, setYear] = useState<number | null>(null);
  const [yearView, setYearView] = useState<YearView | null>(null);
  const [refusal, setRefusal] = useState<ApiRefusal | null>(null);
  const [yearError, setYearError] = useState<string | null>(null);

  const shown = useRef<string | null>(null);

  useEffect(() => {
    let live = true;
    if (shown.current !== taxpayer) {
      shown.current = taxpayer;
      setBook(null);
      setBookError(null);
      setYears([]);
      setYear(null);
      setYearView(null);
      setRefusal(null);
      setYearError(null);
    }
    if (taxpayer.trim() === "") return;
    const tp = encodeURIComponent(taxpayer);
    fetchJson<BookView>(`/api/v1/holdings/${tp}/acb-vs-book`)
      .then((v) => {
        if (!live) return;
        setBook(v);
        setBookError(null);
      })
      .catch((e: unknown) => live && setBookError(errorText(e)));
    fetchJson<{ years: number[] }>(`/api/v1/tax-year/${tp}`)
      .then((r) => {
        if (!live) return;
        setYears(r.years);
        setYear((cur) => (cur !== null && r.years.includes(cur) ? cur : (r.years[0] ?? null)));
      })
      .catch((e: unknown) => live && setYearError(errorText(e)));
    return () => {
      live = false;
    };
  }, [taxpayer, reloadKey]);

  useEffect(() => {
    if (year === null) return;
    let live = true;
    fetchYear(taxpayer, year)
      .then((res) => {
        if (!live) return;
        setYearView(res.view);
        setRefusal(res.refusal);
        setYearError(null);
      })
      .catch((e: unknown) => live && setYearError(errorText(e)));
    return () => {
      live = false;
    };
  }, [taxpayer, year, reloadKey]);

  return { book, bookError, years, year, setYear, yearView, refusal, yearError };
}
