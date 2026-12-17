import type { DriverNotification } from '../model/notification';
import type {
    BundleCandidates,
    DeliveryRequestChange,
    DeliveryRequestDetail,
    DeliveryPage,
    DeliverySignUpForm,
    DeliverySummary,
    ShipmentDetail,
    ShipmentGroup
} from '../model/delivery';
import { apiCall, deliveryLoginIdStore, deliveryTokenStore } from './http';

const delivery = { auth: 'delivery' } as const;

export const deliveryRepository = {
    async login(loginId: string, password: string) {
        const result = await apiCall<{ token: string }>('/api/delivery/auth/login', { method: 'POST', body: { loginId, password } });
        deliveryTokenStore.set(result.token);
        deliveryLoginIdStore.set(loginId);
    },

    /** 브라우저가 받은 FCM 토큰을 기사 기기로 등록한다. 같은 토큰을 회원이 쓰고 있었다면 주인이 기사로 바뀐다. */
    async registerDeviceToken(token: string) {
        await apiCall('/api/delivery/device-token', { ...delivery, method: 'PUT', body: { token, platform: 'WEB' } });
    },

    async unregisterDeviceToken(token: string) {
        await apiCall('/api/delivery/device-token', { ...delivery, method: 'DELETE', body: { token } });
    },

    async getNotifications(): Promise<DriverNotification[]> {
        const result = await apiCall<{ items: DriverNotification[] }>('/api/delivery/notifications', { ...delivery, query: { size: 50 } });
        return result.items;
    },

    async readAllNotifications() {
        await apiCall('/api/delivery/notifications/read', { ...delivery, method: 'POST' });
    },

    async readNotification(notificationId: number) {
        await apiCall(`/api/delivery/notifications/${notificationId}/read`, { ...delivery, method: 'POST' });
    },

    async signUp(form: DeliverySignUpForm) {
        await apiCall('/api/delivery/auth/signup', { method: 'POST', body: form });
    },

    getRequestPage(cursor: string | null = null): Promise<DeliveryPage> {
        return apiCall('/api/delivery/requests', { ...delivery, query: { size: 20, cursor } });
    },

    getRequest(deliveryId: number): Promise<DeliveryRequestDetail> {
        return apiCall(`/api/delivery/requests/${deliveryId}`, delivery);
    },

    async accept(deliveryId: number) {
        await apiCall(`/api/delivery/requests/${deliveryId}`, { ...delivery, method: 'POST' });
    },

    getShipments(): Promise<DeliverySummary[]> {
        return apiCall('/api/delivery/shipments', delivery);
    },

    getShipmentPage(group: ShipmentGroup, cursor: string | null = null): Promise<DeliveryPage> {
        return apiCall('/api/delivery/shipments', { ...delivery, query: { size: 20, cursor, group } });
    },

    getShipment(deliveryId: number): Promise<ShipmentDetail> {
        return apiCall(`/api/delivery/shipments/${deliveryId}`, delivery);
    },

    async pickUp(deliveryId: number) {
        await apiCall(`/api/delivery/shipments/${deliveryId}/pickup`, { ...delivery, method: 'POST' });
    },

    /** 픽업 전에만 취소할 수 있고, 취소하면 다른 배송원에게 요청이 다시 열린다. */
    async cancel(deliveryId: number) {
        await apiCall(`/api/delivery/shipments/${deliveryId}/cancellation`, { ...delivery, method: 'POST' });
    },

    async complete(deliveryId: number) {
        await apiCall(`/api/delivery/shipments/${deliveryId}/completion`, { ...delivery, method: 'POST' });
    },

    /** 서버는 칸 번호만 메모리에 두고 좌표는 저장하지 않는다. */
    async sendLocation(latitude: number, longitude: number) {
        await apiCall('/api/delivery/location', { ...delivery, method: 'PUT', body: { lat: latitude, lng: longitude } });
    },

    getBundleCandidates(): Promise<BundleCandidates> {
        return apiCall('/api/delivery/requests/bundle', delivery);
    }
};

const REQUESTS_CHANGED_EVENT = 'delivery-requests-changed';
const REQUEST_UPSERTED_EVENT = 'delivery-request-upserted';
const REQUEST_REMOVED_EVENT = 'delivery-request-removed';
const BUNDLE_CANDIDATES_CHANGED_EVENT = 'bundle-candidates-changed';
const INITIAL_RECONNECT_DELAY_MILLIS = 1_000;
const MAX_RECONNECT_DELAY_MILLIS = 30_000;

/**
 * 배차 요청 목록이 바뀌면 바뀐 한 건을 [onRequestChange]로 알린다. 화면이 보이는 동안만 서버 SSE에 연결하고, 끊기면 점점 늦게 다시 연결한다.
 * EventSource는 인증 헤더를 붙일 수 없어 fetch 응답 본문을 직접 읽는다.
 * 연결할 때마다 [onChanged]를 한 번 불러 끊긴 사이의 변경도 다시 불러오게 한다. 서버가 바뀐 내용을 읽지 못했을 때도 [onChanged]가 온다.
 * 서버는 배송원 한 명당 연결 수를 제한하므로(초과하면 429) 연결되지 않은 동안은 [onLiveChange]로 알려 화면이 대신 주기적으로 불러오게 한다.
 * 묶음 후보가 바뀌면 이 배송원 연결에만 [onBundleChanged]가 온다.
 */
export function subscribeRequestEvents(
    onChanged: () => void,
    onRequestChange: (change: DeliveryRequestChange) => void,
    onUnauthorized: () => void,
    onLiveChange: (isLive: boolean) => void,
    onBundleChanged: () => void = () => {}
): () => void {
    let closed = false;
    let controller: AbortController | null = null;
    let reconnectTimer: ReturnType<typeof setTimeout> | null = null;
    let reconnectDelay = INITIAL_RECONNECT_DELAY_MILLIS;

    const isVisible = () => document.visibilityState === 'visible';

    const disconnect = () => {
        if (reconnectTimer !== null) clearTimeout(reconnectTimer);
        reconnectTimer = null;
        controller?.abort();
        controller = null;
    };

    const scheduleReconnect = () => {
        if (closed || !isVisible() || reconnectTimer !== null) return;
        reconnectTimer = setTimeout(() => {
            reconnectTimer = null;
            void connect();
        }, reconnectDelay);
        reconnectDelay = Math.min(reconnectDelay * 2, MAX_RECONNECT_DELAY_MILLIS);
    };

    const connect = async () => {
        const token = deliveryTokenStore.get();
        if (closed || !isVisible() || controller !== null || !token) return;
        const current = new AbortController();
        controller = current;
        let shouldReconnect = true;
        try {
            const response = await fetch('/api/delivery/requests/events?payload=true', {
                headers: { Accept: 'text/event-stream', Authorization: `Bearer ${token}` },
                signal: current.signal
            });
            if (response.status === 401) {
                shouldReconnect = false;
                onUnauthorized();
                return;
            }
            if (!response.ok || !response.body) return;
            reconnectDelay = INITIAL_RECONNECT_DELAY_MILLIS;
            onLiveChange(true);
            onChanged();
            await readEvents(response.body, (eventName, data) => {
                if (eventName === REQUEST_UPSERTED_EVENT) onRequestChange({ type: 'upserted', delivery: JSON.parse(data) });
                if (eventName === REQUEST_REMOVED_EVENT) onRequestChange({ type: 'removed', deliveryId: JSON.parse(data).deliveryId });
                if (eventName === REQUESTS_CHANGED_EVENT) onChanged();
                if (eventName === BUNDLE_CANDIDATES_CHANGED_EVENT) onBundleChanged();
            });
        } catch {
            // 화면을 떠나거나 숨겨 연결을 끊은 경우도 여기로 온다
        } finally {
            onLiveChange(false);
            if (controller === current) controller = null;
            if (shouldReconnect && !current.signal.aborted) scheduleReconnect();
        }
    };

    const onVisibilityChange = () => {
        if (isVisible()) {
            reconnectDelay = INITIAL_RECONNECT_DELAY_MILLIS;
            void connect();
        } else {
            disconnect();
        }
    };

    document.addEventListener('visibilitychange', onVisibilityChange);
    void connect();
    return () => {
        closed = true;
        disconnect();
        document.removeEventListener('visibilitychange', onVisibilityChange);
    };
}

async function readEvents(body: ReadableStream<Uint8Array>, onEvent: (eventName: string, data: string) => void) {
    const reader = body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    try {
        for (;;) {
            const { done, value } = await reader.read();
            if (done) break;
            buffer += decoder.decode(value, { stream: true });
            for (;;) {
                const boundary = /\r?\n\r?\n/.exec(buffer);
                if (!boundary) break;
                const event = parseEvent(buffer.slice(0, boundary.index));
                buffer = buffer.slice(boundary.index + boundary[0].length);
                if (event !== null) onEvent(event.name, event.data);
            }
        }
    } finally {
        reader.releaseLock();
    }
}

/** SSE 이벤트 하나의 이름과 데이터. 데이터가 없는 주석·keep-alive면 null. */
function parseEvent(block: string): { name: string; data: string } | null {
    let name = 'message';
    const data: string[] = [];
    for (const line of block.split(/\r?\n/)) {
        if (line.startsWith(':')) continue;
        const separator = line.indexOf(':');
        const field = separator === -1 ? line : line.slice(0, separator);
        const value = separator === -1 ? '' : line.slice(separator + 1).replace(/^ /, '');
        if (field === 'event') name = value;
        if (field === 'data') data.push(value);
    }
    return data.length > 0 ? { name, data: data.join('\n') } : null;
}
