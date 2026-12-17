import { isUnauthorized, toLoadError, toUserMessage, type LoadState } from '../../api/errors';
import { deliveryRepository } from '../../api/deliveryRepository';
import { deliveryTokenStore } from '../../api/http';
import type { DeliveryPage, DeliveryRequestChange, DeliverySummary } from '../../model/delivery';
import { showSnackbar } from '../../ui/snackbar';

type PageState = {
    state: LoadState<DeliverySummary[]>;
    nextCursor: string | null;
    isRefreshing: boolean;
    isLoadingMore: boolean;
    hasLoadMoreError: boolean;
};

const initialState: PageState = {
    state: { status: 'loading' }, nextCursor: null, isRefreshing: false, isLoadingMore: false, hasLoadMoreError: false
};

/** 배차 요청과 내 배차의 상태별 목록. 상세에 다녀와도 이미 읽은 페이지를 유지한다. */
export function createDeliveryPageStore(fetchPage: (cursor: string | null) => Promise<DeliveryPage>) {
    let snapshot = initialState;
    let account: string | null = null;
    let version = 0;
    let refreshing: number | null = null;
    let refreshQueued = false;
    // 조회 중에 온 변경. 응답이 변경 전 상태일 수 있어 응답을 받은 뒤 다시 적용한다.
    let pendingChanges: DeliveryRequestChange[] = [];
    let onUnauthorized = () => {};
    const listeners = new Set<() => void>();

    function update(patch: Partial<PageState>) {
        snapshot = { ...snapshot, ...patch };
        listeners.forEach((listener) => listener());
    }

    function isCurrent(request: number) {
        return request === version && account === deliveryTokenStore.get();
    }

    function fail(error: unknown) {
        if (snapshot.state.status !== 'success') update({ state: toLoadError(error) });
        if (isUnauthorized(error)) onUnauthorized();
        else if (snapshot.state.status === 'success') showSnackbar(toUserMessage(error));
    }

    async function refresh() {
        // 연속 SSE·폴링은 현재 조회가 끝난 뒤 한 번으로 합친다.
        if (refreshing !== null) {
            refreshQueued = true;
            return;
        }
        const request = ++version;
        refreshing = request;
        pendingChanges = [];
        const hasLoadedItems = snapshot.state.status === 'success' && snapshot.state.data.length > 0;
        const boundary = snapshot.nextCursor;
        update({
            isRefreshing: true, isLoadingMore: false, hasLoadMoreError: false,
            ...(snapshot.state.status !== 'success' ? { state: { status: 'loading' } as const } : {})
        });
        try {
            const page = await fetchPage(null);
            if (!isCurrent(request)) return;
            let items = unique([], page.items);
            let cursor = page.nextCursor;
            // 기존 마지막 항목이 사라져도 시각과 ID 경계를 지나면 멈춘다.
            // 끝까지 읽었던 목록(boundary === null)은 갱신도 마지막 페이지까지 읽는다.
            while (cursor !== null && hasLoadedItems && (boundary === null || isNewerCursor(cursor, boundary))) {
                const next = await fetchPage(cursor);
                if (!isCurrent(request)) return;
                items = unique(items, next.items);
                cursor = next.nextCursor;
            }
            update({ state: { status: 'success', data: withChanges(items, cursor, pendingChanges) }, nextCursor: cursor });
        } catch (error) {
            if (isCurrent(request)) fail(error);
        } finally {
            if (refreshing === request) {
                refreshing = null;
                update({ isRefreshing: false });
                if (refreshQueued && account === deliveryTokenStore.get()) {
                    refreshQueued = false;
                    void refresh();
                }
            }
        }
    }

    async function loadMore() {
        const cursor = snapshot.nextCursor;
        if (cursor === null || snapshot.state.status !== 'success' || snapshot.isRefreshing || snapshot.isLoadingMore) return;
        const request = ++version;
        pendingChanges = [];
        update({ isLoadingMore: true, hasLoadMoreError: false });
        try {
            const page = await fetchPage(cursor);
            if (!isCurrent(request) || snapshot.state.status !== 'success') return;
            const items = unique(snapshot.state.data, page.items);
            update({
                state: { status: 'success', data: withChanges(items, page.nextCursor, pendingChanges) },
                nextCursor: page.nextCursor
            });
        } catch (error) {
            if (isCurrent(request)) {
                update({ hasLoadMoreError: true });
                fail(error);
            }
        } finally {
            if (isCurrent(request)) update({ isLoadingMore: false });
        }
    }

    /** 바뀐 한 건만 목록에 반영한다. 아직 목록을 받지 못했으면 목록을 조회한다. */
    function apply(change: DeliveryRequestChange) {
        if (account !== deliveryTokenStore.get()) return;
        if (refreshing !== null || snapshot.isLoadingMore) pendingChanges.push(change);
        else if (snapshot.state.status !== 'success') void refresh();
        if (snapshot.state.status !== 'success') return;
        update({ state: { status: 'success', data: withChanges(snapshot.state.data, snapshot.nextCursor, [change]) } });
    }

    return {
        getSnapshot: () => snapshot,
        subscribe(listener: () => void) {
            listeners.add(listener);
            return () => { listeners.delete(listener); };
        },
        enter(navigateToLogin: () => void) {
            const token = deliveryTokenStore.get();
            if (account !== token) {
                ++version;
                account = token;
                refreshing = null;
                refreshQueued = false;
                pendingChanges = [];
                snapshot = initialState;
            }
            onUnauthorized = navigateToLogin;
            void refresh();
        },
        refresh,
        loadMore,
        apply
    };
}

function unique(current: DeliverySummary[], incoming: DeliverySummary[]) {
    const seen = new Set(current.map((item) => item.deliveryId));
    return [...current, ...incoming.filter((item) => {
        if (seen.has(item.deliveryId)) return false;
        seen.add(item.deliveryId);
        return true;
    })];
}

function withChanges(items: DeliverySummary[], nextCursor: string | null, changes: DeliveryRequestChange[]) {
    return changes.reduce((current, change) => {
        if (change.type === 'removed') return current.filter((item) => item.deliveryId !== change.deliveryId);
        const { delivery } = change;
        if (current.some((item) => item.deliveryId === delivery.deliveryId)) {
            return current.map((item) => (item.deliveryId === delivery.deliveryId ? delivery : item));
        }
        const position = cursorOf(delivery);
        // 커서보다 오래된 요청은 아직 읽지 않은 페이지에 있어 스크롤할 때 들어온다. 커서 자리의 요청은 이미 읽은 목록의 마지막이다.
        if (nextCursor !== null && isNewerCursor(nextCursor, position)) return current;
        const index = current.findIndex((item) => isNewerCursor(position, cursorOf(item)));
        return index === -1 ? [...current, delivery] : [...current.slice(0, index), delivery, ...current.slice(index)];
    }, items);
}

// 서버는 초 아래 자릿수를 필요한 만큼만 보내므로(없거나 3·6자리) 마이크로초로 맞춘다.
function cursorOf({ requestedAt = '', deliveryId }: DeliverySummary) {
    const [seconds, fraction = ''] = requestedAt.replace('Z', '').split('.');
    return `${Date.parse(`${seconds}Z`) / 1000}${fraction.slice(0, 6).padEnd(6, '0')}_${deliveryId}`;
}

// 서버 DeliveryCursor의 epoch 마이크로초_ID 순서를 정밀도 손실 없이 비교한다.
function isNewerCursor(cursor: string, boundary: string) {
    const [time, id] = cursor.split('_').map(BigInt);
    const [boundaryTime, boundaryId] = boundary.split('_').map(BigInt);
    return time > boundaryTime || (time === boundaryTime && id > boundaryId);
}

export const requestPageStore = createDeliveryPageStore((cursor) => deliveryRepository.getRequestPage(cursor));
export const inProgressPageStore = createDeliveryPageStore((cursor) => deliveryRepository.getShipmentPage('IN_PROGRESS', cursor));
export const deliveredPageStore = createDeliveryPageStore((cursor) => deliveryRepository.getShipmentPage('DELIVERED', cursor));
