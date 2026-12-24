import * as React from "react";
import { keepPreviousData, QueryClient, useInfiniteQuery, useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { api } from "./api";
import { compareNames } from "./utils";
import { useUI } from "@/stores/ui";
import type {
  AIProvider,
  AISuggestion,
  Collection,
  Channel,
  CustomField,
  Invite,
  NotificationPrefs,
  Share,
  SimilarDoc,
  VersionInfo,
  WatchedFolder,
  Workflow,
  DirectoryEntry,
  DocQuery,
  Document,
  DocumentList,
  HistoryEntry,
  Me,
  Note,
  Notification,
  Page,
  SavedView,
  Stats,
  Status,
  TaxonomyItem,
  TaxonomyKind,
  Upcoming,
} from "./types";

export const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      staleTime: 15_000,
      retry: (count, err) => {
        const status = (err as { status?: number }).status ?? 0;
        return status >= 500 && count < 2;
      },
      refetchOnWindowFocus: true,
    },
  },
});

export const keys = {
  status: ["status"] as const,
  me: ["me"] as const,
  taxonomy: (kind: TaxonomyKind, spaceId?: string) => ["taxonomy", kind, spaceId ?? "all"] as const,
  documents: (q: DocQuery) => ["documents", q] as const,
  document: (id: string) => ["document", id] as const,
  notes: (id: string) => ["document", id, "notes"] as const,
  history: (id: string) => ["document", id, "history"] as const,
  pages: (id: string) => ["document", id, "pages"] as const,
  stats: ["stats"] as const,
  views: ["saved-views"] as const,
  notifications: ["notifications"] as const,
  directory: ["directory"] as const,
  channels: ["channels"] as const,
};

export function useStatus() {
  return useQuery({ queryKey: keys.status, queryFn: () => api.get<Status>("/status"), staleTime: 60_000 });
}

export function useMe(enabled = true) {
  return useQuery({ queryKey: keys.me, queryFn: () => api.get<Me>("/me"), enabled, staleTime: 60_000, retry: false });
}

export function useTaxonomy(kind: TaxonomyKind, spaceId?: string) {
  return useQuery({
    queryKey: keys.taxonomy(kind, spaceId),
    queryFn: () => api.get<{ items: TaxonomyItem[] }>(`/${kind}`, { space_id: spaceId }).then((r) => r.items),
    staleTime: 60_000,
  });
}

/** A search that lists everything with this tag, sender or type, in every space that has one of that name. */
export function nameSearch(prefix: "tag" | "from" | "type", name: string) {
  return /\s/.test(name) ? `${prefix}:"${name}"` : `${prefix}:${name}`;
}

/**
 * Document types that have documents, most used first. The same type name can exist in
 * several spaces; it is listed once (a `type:` search matches all of them).
 */
export function useDocumentTypes() {
  const types = useTaxonomy("document-types");
  return React.useMemo(() => {
    const byName = new Map<string, { name: string; count: number }>();
    for (const t of types.data ?? []) {
      const k = t.name.toLowerCase();
      const cur = byName.get(k);
      if (cur) cur.count += t.document_count;
      else byName.set(k, { name: t.name, count: t.document_count });
    }
    return [...byName.values()].filter((t) => t.count > 0).sort((a, b) => b.count - a.count || compareNames(a.name, b.name));
  }, [types.data]);
}

/** Turns UI filters into API query params. */
export function docParams(q: DocQuery, cursor?: string | null) {
  return {
    q: q.q,
    space_id: q.space_id,
    tag_id: q.tag_id,
    correspondent_id: q.correspondent_id,
    document_type_id: q.document_type_id,
    date_from: q.date_from,
    date_to: q.date_to,
    inbox: q.inbox === undefined ? undefined : String(q.inbox),
    status: q.status,
    untagged: q.untagged,
    trash: q.trash,
    sort: q.sort,
    mode: q.mode,
    collection_id: q.collection_id,
    cursor: cursor ?? undefined,
    limit: 60,
  };
}

/**
 * Refreshing a document list fetches every page loaded so far again, one after another: a list
 * scrolled this far is refreshed only after a change made here, not on its own.
 */
const LONG_LIST_PAGES = 5;
const isLongList = (q: { state: { data?: unknown } }) => ((q.state.data as { pages?: unknown[] } | undefined)?.pages?.length ?? 0) > LONG_LIST_PAGES;

export function useDocuments(q: DocQuery, opts: { refetchWhileProcessing?: boolean } = {}) {
  return useInfiniteQuery({
    queryKey: keys.documents(q),
    queryFn: ({ pageParam, signal }) => api.get<DocumentList>("/documents", docParams(q, pageParam), signal),
    initialPageParam: null as string | null,
    getNextPageParam: (last) => last.next_cursor,
    placeholderData: keepPreviousData,
    refetchOnWindowFocus: (query) => !isLongList(query),
    refetchInterval: (query) => {
      if (!opts.refetchWhileProcessing || isLongList(query)) return false;
      const pages = query.state.data?.pages ?? [];
      if (!pages.some((p) => p.items.some((d) => d.status === "processing"))) return false;
      return pages.length > 2 ? 10_000 : 4000;
    },
  });
}

/**
 * How many of the documents matching the current filters have each tag, sender and type: the
 * numbers in the filter menus. Counting walks every matching document, so it is asked for only
 * once a filter menu has been opened, not with every list (and every refresh of one).
 */
export function useFacets(q: DocQuery, enabled: boolean) {
  return useQuery<DocumentList["facets"] | null>({
    queryKey: ["documents", "facets", q],
    queryFn: ({ signal }) => api.get<DocumentList>("/documents", { ...docParams(q), facets: true, limit: 1 }, signal).then((r) => r.facets ?? null),
    enabled,
    staleTime: 30_000,
    placeholderData: keepPreviousData,
  });
}

export function useDocument(id: string, opts: { enabled?: boolean } = {}) {
  return useQuery({
    enabled: opts.enabled ?? true,
    queryKey: keys.document(id),
    queryFn: () => api.get<Document>(`/documents/${id}`),
    refetchInterval: (q) => (q.state.data?.status === "processing" ? 3000 : false),
  });
}

export function useNotes(id: string) {
  return useQuery({ queryKey: keys.notes(id), queryFn: () => api.get<{ items: Note[] }>(`/documents/${id}/notes`).then((r) => r.items) });
}

export function useHistory(id: string, enabled: boolean) {
  return useQuery({
    queryKey: keys.history(id),
    queryFn: () => api.get<{ items: HistoryEntry[] }>(`/documents/${id}/history`).then((r) => r.items),
    enabled,
  });
}

export function usePages(id: string, enabled: boolean) {
  return useQuery({
    queryKey: keys.pages(id),
    queryFn: () => api.get<{ items: Page[] }>(`/documents/${id}/pages`).then((r) => r.items),
    enabled,
  });
}

export function useStats() {
  return useQuery({
    queryKey: keys.stats,
    queryFn: () => api.get<Stats>("/documents/stats"),
    refetchInterval: (q) => ((q.state.data?.processing ?? 0) > 0 ? 5000 : false),
  });
}

export function useSavedViews() {
  return useQuery({ queryKey: keys.views, queryFn: () => api.get<{ items: SavedView[] }>("/saved-views").then((r) => r.items) });
}

export function useNotifications() {
  return useQuery({
    queryKey: keys.notifications,
    queryFn: () => api.get<{ items: Notification[]; unread: number }>("/notifications", { limit: 30 }),
    refetchInterval: 60_000,
  });
}

export function useDirectory() {
  return useQuery({
    queryKey: keys.directory,
    queryFn: () => api.get<{ items: DirectoryEntry[] }>("/users/directory").then((r) => r.items),
    staleTime: 5 * 60_000,
  });
}

export function useChannels() {
  return useQuery({
    queryKey: keys.channels,
    queryFn: () => api.get<{ items: Channel[]; event_types: string[]; email_ready?: boolean }>("/notification-channels"),
  });
}

/** Changes the theme here and on the account, so other devices follow. */
export function saveTheme(theme: "light" | "dark" | "system") {
  useUI.getState().setTheme(theme);
  api.patch("/me", { theme }).catch(() => undefined);
}

/** Invalidate everything that lists documents after a change. */
export function invalidateDocuments(qc: QueryClient, id?: string) {
  qc.invalidateQueries({ queryKey: ["documents"] });
  qc.invalidateQueries({ queryKey: keys.stats });
  qc.invalidateQueries({ queryKey: keys.me }); // each space's document count (sidebar, Home)
  if (id) qc.invalidateQueries({ queryKey: keys.document(id) });
}

let liveTimer: ReturnType<typeof setTimeout> | undefined;

/**
 * After a live event about documents: one refresh for a burst of them (an import finishing
 * document by document), and long-scrolled lists are only marked out of date.
 */
export function invalidateDocumentsLive(qc: QueryClient) {
  if (liveTimer) return;
  liveTimer = setTimeout(() => {
    liveTimer = undefined;
    qc.invalidateQueries({ queryKey: ["documents"], predicate: (q) => !isLongList(q) });
    qc.invalidateQueries({ queryKey: ["documents"], predicate: isLongList, refetchType: "none" });
    qc.invalidateQueries({ queryKey: keys.stats });
    qc.invalidateQueries({ queryKey: keys.me });
  }, 2000);
}

export type DocPatch = Partial<{
  title: string;
  document_date: string | null;
  correspondent_id: string | null;
  document_type_id: string | null;
  tag_ids: string[];
  add_tag_ids: string[];
  remove_tag_ids: string[];
  language: string;
  asn: number | null;
  physical_location: string;
  inbox: boolean;
  space_id: string;
  custom_fields: Record<string, unknown>;
}>;

export function useUpdateDocument(id: string) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: ({ patch, version }: { patch: DocPatch; version?: number }) =>
      api.patch<Document>(`/documents/${id}`, patch, version !== undefined ? { "If-Match": `"${version}"` } : undefined),
    onSuccess: (doc, { patch }) => {
      qc.setQueryData(keys.document(id), doc);
      qc.invalidateQueries({ queryKey: ["documents"] });
      qc.invalidateQueries({ queryKey: keys.stats });
      qc.invalidateQueries({ queryKey: keys.history(id) });
      if (patch.space_id) qc.invalidateQueries({ queryKey: keys.me }); // moved: both spaces' counts
    },
  });
}

export function useCreateTaxonomy(kind: TaxonomyKind) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (body: { space_id: string; name: string; color?: string }) => api.post<TaxonomyItem>(`/${kind}`, body),
    onSuccess: () => qc.invalidateQueries({ queryKey: ["taxonomy", kind] }),
  });
}

/* ---------------------------------------------------------------- Newer features */

/** Collections you can see; with docId, the ones holding that document. */
export function useCollections(docId?: string) {
  return useQuery({
    queryKey: ["collections", docId ?? "all"],
    queryFn: () => api.get<{ items: Collection[] }>("/collections", { document_id: docId }).then((r) => r.items),
    staleTime: 30_000,
  });
}

/** Dates set to remind (expiry, renewal…) in the next 90 days and the last 30. */
export function useUpcoming() {
  return useQuery({
    queryKey: ["reminders"],
    queryFn: () => api.get<{ items: Upcoming[] }>("/reminders").then((r) => r.items),
    staleTime: 5 * 60_000,
  });
}

export function useCustomFields(spaceId?: string) {
  return useQuery({
    queryKey: ["custom-fields", spaceId ?? "all"],
    queryFn: () => api.get<{ items: CustomField[] }>("/custom-fields", { space_id: spaceId }).then((r) => r.items),
    staleTime: 60_000,
  });
}

export function useSuggestions(docId: string, enabled = true) {
  return useQuery({
    queryKey: ["document", docId, "suggestions"],
    queryFn: () => api.get<{ items: AISuggestion[] }>(`/documents/${docId}/suggestions`).then((r) => r.items),
    enabled,
  });
}

export function useSimilar(docId: string, enabled: boolean) {
  return useQuery({
    queryKey: ["document", docId, "similar"],
    queryFn: () => api.get<{ items: SimilarDoc[] }>(`/documents/${docId}/similar`).then((r) => r.items),
    enabled,
    retry: false,
  });
}

export function useVersions(docId: string, enabled: boolean) {
  return useQuery({
    queryKey: ["document", docId, "versions"],
    queryFn: () => api.get<{ items: VersionInfo[] }>(`/documents/${docId}/versions`).then((r) => r.items),
    enabled,
  });
}

export function useShares(docId?: string) {
  return useQuery({
    queryKey: ["shares", docId ?? "all"],
    queryFn: () => api.get<{ items: Share[] }>("/shares", { document_id: docId }).then((r) => r.items),
  });
}

export function useAIProviders() {
  return useQuery({ queryKey: ["ai-providers"], queryFn: () => api.get<{ items: AIProvider[] }>("/admin/ai/providers").then((r) => r.items) });
}

export function useInvites() {
  return useQuery({ queryKey: ["invites"], queryFn: () => api.get<{ items: Invite[] }>("/admin/invites").then((r) => r.items) });
}

export function useFolders() {
  return useQuery({ queryKey: ["folders"], queryFn: () => api.get<{ items: WatchedFolder[]; roots: string[] }>("/admin/folders") });
}

export function useWorkflows(spaceId?: string) {
  return useQuery({
    queryKey: ["workflows", spaceId ?? "all"],
    queryFn: () => api.get<{ items: Workflow[] }>("/workflows", { space_id: spaceId }).then((r) => r.items),
  });
}

export function useNotificationPrefs() {
  return useQuery({ queryKey: ["notification-prefs"], queryFn: () => api.get<NotificationPrefs>("/me/notification-prefs") });
}

/** True when an AI provider is configured and enabled (cached: it rarely changes). */
export function useAIEnabled() {
  return useQuery({
    queryKey: ["ai-enabled"],
    queryFn: () => api.get<{ enabled: boolean; chat: boolean; embeddings: boolean }>("/ai/status").catch(() => ({ enabled: false, chat: false, embeddings: false })),
    staleTime: 5 * 60_000,
  });
}
