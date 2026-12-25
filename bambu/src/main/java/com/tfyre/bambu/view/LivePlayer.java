package com.tfyre.bambu.view;

import com.vaadin.flow.component.html.Div;

/**
 * The live camera of a printer that has a stream (the H2D), wherever one is shown.
 * <p>
 * WebRTC first: it is the quickest, but goes straight to the camera server over UDP, which only works on the home
 * network. After 3 seconds without a picture it plays the same stream as HLS, which is ordinary web traffic. Until
 * 2026-12-22 only the Printers page did that; the others framed the camera server's own player, which has no such
 * fallback and showed "peer connection closed" to anyone away from home.
 */
public class LivePlayer extends Div {

    /** How the picture meets the box: whole with bars, or stretched to it (when positions on the picture matter). */
    public enum Fit {
        CONTAIN, FILL
    }

    public LivePlayer(final String streamUrl, final boolean controls, final Fit fit) {
        addClassName("live-view");
        // On every attach, not once: a component that is shown again gets a new, empty element in the browser.
        // HLS goes through nginx /_hlsstream/ to mediamtx:8888; hls.js comes from /hls.min.js in META-INF/resources.
        addAttachListener(e -> getElement().executeJs("""
                // Attached again (a tab reopened, a tile moved): start over in an empty box
                if (this.bfStop) this.bfStop();
                this.replaceChildren();
                const root = this;
                let stopped = false, hls = null;
                const whepUrl = new URL($0 + '/whep', window.location.href).toString();
                const hlsUrl  = new URL($0.replace('/_camerastream/', '/_hlsstream/') + '/index.m3u8', window.location.href).toString();
                const hlsJsUrl = new URL('/hls.min.js', window.location.href).toString();

                const video = document.createElement('video');
                video.autoplay = true; video.muted = true; video.playsInline = true; video.controls = $1;
                video.style.cssText = 'width:100%;height:100%;object-fit:' + $2 + ';display:block;background:#000;';
                this.appendChild(video);

                // Says what is going on while there is no picture
                const status = document.createElement('div');
                status.className = 'live-status';
                status.textContent = 'Connecting…';
                this.appendChild(status);
                video.addEventListener('playing', () => { status.style.display = 'none'; });

                let mode = 'whep', connected = false; // 'whep' | 'hls'
                let pc = null, retryTimeout = null, fallbackTimer = null;
                let sessionUrl = '', offerIceUfrag = '', offerIcePwd = '', offerMedias = [], queuedCandidates = [];

                // ── HLS fallback ──────────────────────────────────────────────────────────
                const setupHlsJs = () => {
                    if (stopped) return;
                    status.textContent = 'Loading video…';
                    hls = new Hls({ backBufferLength: 4, enableWorker: false });
                    hls.loadSource(hlsUrl);
                    hls.attachMedia(video);
                    hls.on(Hls.Events.MANIFEST_PARSED, () => { status.style.display = 'none'; video.play().catch(() => {}); });
                    const mine = hls;
                    // Use hls.js recommended recovery — avoids destroy() which triggers
                    // Firefox's native "no video" error overlay via video.removeAttribute('src')
                    let mediaRecovered = false;
                    hls.on(Hls.Events.ERROR, (e, d) => {
                        if (!d.fatal || stopped) return;
                        status.style.display = '';
                        status.textContent = 'Video lost, trying again…';
                        console.warn('live view', d.type, d.details);
                        if (d.type === Hls.ErrorTypes.NETWORK_ERROR) {
                            // Network hiccup — just retry loading
                            setTimeout(() => { if (!stopped) { mine.loadSource(hlsUrl); mine.startLoad(); } }, 3000);
                        } else if (d.type === Hls.ErrorTypes.MEDIA_ERROR && !mediaRecovered) {
                            mediaRecovered = true;
                            mine.recoverMediaError();
                        } else {
                            // Unrecoverable — blank the src BEFORE destroy so Firefox
                            // does not flash its native error overlay
                            video.src = '';
                            mine.destroy();
                            setTimeout(setupHlsJs, 4000);
                        }
                    });
                };
                const tryNativeHls = () => {
                    // Old iOS without MSE — native <video> HLS only option
                    status.textContent = 'Loading video…';
                    video.src = hlsUrl;
                    video.load();
                    video.addEventListener('canplay', () => { status.style.display = 'none'; video.play().catch(() => {}); }, { once: true });
                    video.addEventListener('error', () => { status.textContent = 'HLS err: ' + (video.error ? video.error.code : '?'); }, { once: true });
                };
                const startHls = () => {
                    if (stopped) return;
                    mode = 'hls';
                    video.srcObject = null;
                    status.textContent = 'Loading video…';
                    // Always prefer hls.js (Chrome, Firefox, iOS 17+ with MSE).
                    // Only fall back to native <video> HLS for old iOS without MediaSource.
                    const afterLoad = () => {
                        if (stopped) return;
                        if (typeof Hls !== 'undefined' && Hls.isSupported()) {
                            setupHlsJs();
                        } else if (video.canPlayType('application/vnd.apple.mpegurl')) {
                            tryNativeHls(); // old iOS only
                        } else {
                            status.textContent = 'This browser cannot play the video';
                        }
                    };
                    if (typeof Hls !== 'undefined') {
                        afterLoad();
                    } else {
                        status.textContent = 'Loading video…';
                        const s = document.createElement('script');
                        s.src = hlsJsUrl; // served from bambuweb, no CDN
                        s.onload = afterLoad;
                        s.onerror = () => {
                            if (video.canPlayType('application/vnd.apple.mpegurl')) { tryNativeHls(); }
                            else { status.textContent = 'The video player did not load'; }
                        };
                        document.head.appendChild(s);
                    }
                };

                // ── WHEP ──────────────────────────────────────────────────────────────────
                const unquoteCredential = (v) => JSON.parse('"' + v + '"');
                const linkToIceServers = (links) => (!links ? [] : links.split(', ').map((link) => {
                    const m = link.match(/^<(.+?)>; rel="ice-server"(; username="(.*?)"; credential="(.*?)"; credential-type="password")?/i);
                    const ret = {urls: [m[1]]};
                    if (m[3]) { ret.username = unquoteCredential(m[3]); ret.credential = unquoteCredential(m[4]); ret.credentialType = 'password'; }
                    return ret;
                }));
                const parseOffer = (sdp) => {
                    const ret = {iceUfrag: '', icePwd: '', medias: []};
                    for (const line of sdp.split('\\r\\n')) {
                        if (line.startsWith('m=')) ret.medias.push(line.slice(2));
                        else if (!ret.iceUfrag && line.startsWith('a=ice-ufrag:')) ret.iceUfrag = line.slice(12);
                        else if (!ret.icePwd && line.startsWith('a=ice-pwd:')) ret.icePwd = line.slice(10);
                    }
                    return ret;
                };
                const sendLocalCandidates = (candidates) => {
                    if (!sessionUrl || !candidates.length) return;
                    let frag = 'a=ice-ufrag:' + offerIceUfrag + '\\r\\na=ice-pwd:' + offerIcePwd + '\\r\\n';
                    const byMedia = {};
                    candidates.forEach(c => { const m = c.sdpMLineIndex; (byMedia[m] = byMedia[m] || []).push(c); });
                    let mid = 0;
                    for (const media of offerMedias) {
                        if (byMedia[mid]) { frag += 'm=' + media + '\\r\\na=mid:' + mid + '\\r\\n'; byMedia[mid].forEach(c => { frag += 'a=' + c.candidate + '\\r\\n'; }); }
                        mid++;
                    }
                    fetch(sessionUrl, {method: 'PATCH', headers: {'Content-Type': 'application/trickle-ice-sdpfrag', 'If-Match': '*'}, body: frag}).catch(() => {});
                };
                // Cleans up the current WHEP session only — does NOT touch fallbackTimer
                // (fallbackTimer counts down independently across retries)
                const cleanupWhepSession = () => {
                    clearTimeout(retryTimeout); retryTimeout = null;
                    if (pc) { try { pc.close(); } catch(e) {} pc = null; }
                    if (sessionUrl) { fetch(sessionUrl, {method: 'DELETE'}).catch(() => {}); sessionUrl = ''; }
                    queuedCandidates = [];
                };
                const onWhepError = () => {
                    if (mode === 'hls' || stopped) return;
                    cleanupWhepSession();
                    status.style.display = '';
                    status.textContent = 'Connecting…';
                    retryTimeout = setTimeout(() => { retryTimeout = null; if (mode === 'whep') loadStream(); }, 2000);
                };
                const loadStream = () => {
                    if (mode === 'hls' || stopped) return;
                    // Set the fallback timer only once — it survives WHEP retries.
                    // If ICE never connects within 3 s (external access), we switch to HLS.
                    if (!fallbackTimer) {
                        fallbackTimer = setTimeout(() => {
                            fallbackTimer = null;
                            // No way through from here (outside the network): the next player on this page need not wait
                            if (!connected) window.bfNoWebRtc = true;
                            cleanupWhepSession();
                            clearTimeout(retryTimeout); retryTimeout = null;
                            startHls();
                        }, 3000);
                    }
                    fetch(whepUrl, {method: 'OPTIONS'})
                        .then(res => {
                            if (mode === 'hls' || stopped) return;
                            pc = new RTCPeerConnection({iceServers: linkToIceServers(res.headers.get('Link')), sdpSemantics: 'unified-plan'});
                            pc.addTransceiver('video', {direction: 'sendrecv'});
                            pc.addTransceiver('audio', {direction: 'sendrecv'});
                            pc.onicecandidate = (e) => { if (!e.candidate) return; if (!sessionUrl) queuedCandidates.push(e.candidate); else sendLocalCandidates([e.candidate]); };
                            pc.oniceconnectionstatechange = () => {
                                if (!pc) return;
                                // WHEP connected — cancel HLS fallback permanently
                                if (pc.iceConnectionState === 'connected') { connected = true; clearTimeout(fallbackTimer); fallbackTimer = null; }
                                if (pc.iceConnectionState === 'disconnected' || pc.iceConnectionState === 'failed') onWhepError();
                            };
                            pc.ontrack = (e) => { video.srcObject = e.streams[0]; status.style.display = 'none'; };
                            pc.createOffer().then(offer => {
                                const parsed = parseOffer(offer.sdp);
                                offerIceUfrag = parsed.iceUfrag; offerIcePwd = parsed.icePwd; offerMedias = parsed.medias;
                                pc.setLocalDescription(offer);
                                fetch(whepUrl, {method: 'POST', headers: {'Content-Type': 'application/sdp'}, body: offer.sdp})
                                    .then(res => { if (res.status !== 201) throw new Error('status ' + res.status); sessionUrl = new URL(res.headers.get('location'), window.location.href).toString(); return res.text(); })
                                    .then(sdp => { pc.setRemoteDescription({type: 'answer', sdp}); if (queuedCandidates.length) { sendLocalCandidates(queuedCandidates); queuedCandidates = []; } })
                                    .catch(onWhepError);
                            }).catch(onWhepError);
                        }).catch(onWhepError);
                };
                // A page the user leaves keeps its elements in memory: without this the video went on downloading
                let away = 0;
                const watch = setInterval(() => { away = root.isConnected ? 0 : away + 1; if (away > 1) root.bfStop(); }, 2000);
                this.bfStop = () => {
                    stopped = true;
                    clearInterval(watch);
                    clearTimeout(fallbackTimer); fallbackTimer = null;
                    cleanupWhepSession();
                    if (hls) { try { hls.destroy(); } catch (e) {} hls = null; }
                    video.srcObject = null;
                    root.bfStop = null;
                };
                if (window.bfNoWebRtc) startHls(); else loadStream();
                """, streamUrl, controls, fit.name().toLowerCase(java.util.Locale.ROOT)));
    }
}
