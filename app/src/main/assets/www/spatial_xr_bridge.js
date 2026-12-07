(function () {
  if (window.__SPATIAL_XR_INSTALLED__) return;
  window.__SPATIAL_XR_INSTALLED__ = true;

  // Живое состояние от нативного Android-слоя (60Hz)
  const state = {
    headMat: [1,0,0, 0,1,0, 0,0,1],
    recenterYaw: 0,
    needRecenter: true,
    lastYaw: 0,
    lastPitch: 0,
    hands: [],
    axes: [0, 0, 0, 0],
    buttons: {},
    gyroMouseOn: true,
    sbsMirrorOn: false,
    ipd: 0.064
  };

  function getCam3() {
    const cy = Math.cos(-state.recenterYaw), sy = Math.sin(-state.recenterYaw), m = state.headMat;
    return [
      cy*m[0] + sy*m[6], cy*m[1] + sy*m[7], cy*m[2] + sy*m[8],
      m[3],              m[4],              m[5],
      -sy*m[0] + cy*m[6], -sy*m[1] + cy*m[7], -sy*m[2] + cy*m[8]
    ];
  }

  function mat3ToQuat(m) {
    const tr = m[0] + m[4] + m[8];
    let x, y, z, w;
    if (tr > 0) {
      const s = Math.sqrt(tr + 1.0) * 2;
      w = 0.25 * s; x = (m[7] - m[5]) / s; y = (m[2] - m[6]) / s; z = (m[3] - m[1]) / s;
    } else if (m[0] > m[4] && m[0] > m[8]) {
      const s = Math.sqrt(1.0 + m[0] - m[4] - m[8]) * 2;
      w = (m[7] - m[5]) / s; x = 0.25 * s; y = (m[1] + m[3]) / s; z = (m[2] + m[6]) / s;
    } else if (m[4] > m[8]) {
      const s = Math.sqrt(1.0 + m[4] - m[0] - m[8]) * 2;
      w = (m[2] - m[6]) / s; x = (m[1] + m[3]) / s; y = 0.25 * s; z = (m[5] + m[7]) / s;
    } else {
      const s = Math.sqrt(1.0 + m[8] - m[0] - m[4]) * 2;
      w = (m[3] - m[1]) / s; x = (m[2] + m[6]) / s; y = (m[5] + m[7]) / s; z = 0.25 * s;
    }
    return { x, y, z, w };
  }

  function makePerspective(fovRad, aspect, near, far) {
    const f = 1 / Math.tan(fovRad / 2), nf = 1 / (near - far);
    return new Float32Array([f/aspect,0,0,0, 0,f,0,0, 0,0,(far+near)*nf,-1, 0,0,2*far*near*nf,0]);
  }

  function makeRigidTransform(pos, ori) {
    const x = ori.x, y = ori.y, z = ori.z, w = ori.w;
    const x2 = x+x, y2 = y+y, z2 = z+z;
    const xx = x*x2, xy = x*y2, xz = x*z2, yy = y*y2, yz = y*z2, zz = z*z2;
    const wx = w*x2, wy = w*y2, wz = w*z2;
    const mat = new Float32Array([
      1-(yy+zz), xy+wz, xz-wy, 0,
      xy-wz, 1-(xx+zz), yz+wx, 0,
      xz+wy, yz-wx, 1-(xx+yy), 0,
      pos.x, pos.y, pos.z, 1
    ]);
    const inv = new Float32Array(16);
    inv[0]=mat[0]; inv[1]=mat[4]; inv[2]=mat[8];  inv[3]=0;
    inv[4]=mat[1]; inv[5]=mat[5]; inv[6]=mat[9];  inv[7]=0;
    inv[8]=mat[2]; inv[9]=mat[6]; inv[10]=mat[10]; inv[11]=0;
    inv[12]=-(inv[0]*pos.x + inv[4]*pos.y + inv[8]*pos.z);
    inv[13]=-(inv[1]*pos.x + inv[5]*pos.y + inv[9]*pos.z);
    inv[14]=-(inv[2]*pos.x + inv[6]*pos.y + inv[10]*pos.z);
    inv[15]=1;
    return {
      position: { x: pos.x, y: pos.y, z: pos.z, w: 1 },
      orientation: { x, y, z, w },
      matrix: mat,
      inverse: { matrix: inv }
    };
  }

  function recenter() {
    const fx = -state.headMat[2], fz = -state.headMat[8];
    state.recenterYaw = Math.atan2(fx, -fz);
  }

  // ==================== 1. WEBXR POLYFILL (navigator.xr) ====================
  if (!navigator.xr) {
    class SpatialXRWebGLLayer {
      constructor(session, gl) {
        this.session = session;
        this.context = gl;
        this.framebuffer = null;
        this.framebufferWidth = gl.canvas.width || window.innerWidth;
        this.framebufferHeight = gl.canvas.height || window.innerHeight;
      }
      getViewport(view) {
        const w = this.context.canvas.width || window.innerWidth;
        const h = this.context.canvas.height || window.innerHeight;
        const hw = Math.floor(w / 2);
        return view.eye === 'left'
          ? { x: 0, y: 0, width: hw, height: h }
          : { x: hw, y: 0, width: w - hw, height: h };
      }
    }
    window.XRWebGLLayer = SpatialXRWebGLLayer;

    class SpatialXRSession extends EventTarget {
      constructor() {
        super();
        this.renderState = { baseLayer: null, depthNear: 0.05, depthFar: 100.0 };
        this.visibilityState = 'visible';
        this.ended = false;
        this._rafId = 0;
        this.leftSpace = { _side: 'left' };
        this.rightSpace = { _side: 'right' };
        this.inputSources = [
          { handedness: 'left', targetRayMode: 'tracked-pointer', targetRaySpace: this.leftSpace, gripSpace: this.leftSpace, profiles: ['oculus-touch'], gamepad: { axes: [0,0,0,0], buttons: Array.from({length:6}, () => ({pressed:false,touched:false,value:0})) } },
          { handedness: 'right', targetRayMode: 'tracked-pointer', targetRaySpace: this.rightSpace, gripSpace: this.rightSpace, profiles: ['oculus-touch'], gamepad: { axes: [0,0,0,0], buttons: Array.from({length:6}, () => ({pressed:false,touched:false,value:0})) } }
        ];
      }
      updateRenderState(st) { Object.assign(this.renderState, st); }
      requestReferenceSpace(type) { return Promise.resolve({ type }); }
      end() { this.ended = true; this.dispatchEvent(new Event('end')); return Promise.resolve(); }
      requestAnimationFrame(cb) {
        return window.requestAnimationFrame((t) => {
          if (this.ended) return;
          const cam3 = getCam3();
          const headOri = mat3ToQuat(cam3);
          const layer = this.renderState.baseLayer;
          const aspect = layer ? ((layer.context.canvas.width / 2) / (layer.context.canvas.height || 1)) : 1;
          const proj = makePerspective(1.35, aspect, this.renderState.depthNear || 0.05, this.renderState.depthFar || 100.0);
          const halfIpd = state.ipd * 0.5;

          const leftT  = makeRigidTransform({ x: -cam3[0]*halfIpd, y: 1.6 - cam3[3]*halfIpd, z: -cam3[6]*halfIpd }, headOri);
          const rightT = makeRigidTransform({ x:  cam3[0]*halfIpd, y: 1.6 + cam3[3]*halfIpd, z:  cam3[6]*halfIpd }, headOri);

          const views = [
            { eye: 'left',  projectionMatrix: proj, transform: leftT },
            { eye: 'right', projectionMatrix: proj, transform: rightT }
          ];

          // Обновляем кнопки и стики виртуальных контроллеров
          const rTrig = !!(state.buttons['R1'] || state.buttons['R2'] || (state.hands[0] && state.hands[0].pinch));
          const lTrig = !!(state.buttons['L1'] || state.buttons['L2'] || (state.hands[1] && state.hands[1].pinch));
          this.inputSources[0].gamepad.buttons[0] = { pressed: lTrig, touched: lTrig, value: lTrig ? 1 : 0 };
          this.inputSources[1].gamepad.buttons[0] = { pressed: rTrig, touched: rTrig, value: rTrig ? 1 : 0 };
          this.inputSources[0].gamepad.axes = [0, 0, state.axes[0] || 0, state.axes[1] || 0];
          this.inputSources[1].gamepad.axes = [0, 0, state.axes[2] || 0, state.axes[3] || 0];

          const frame = {
            session: this,
            getViewerPose: () => ({ transform: makeRigidTransform({ x: 0, y: 1.6, z: 0 }, headOri), views }),
            getPose: (space) => {
              const isLeft = space && space._side === 'left';
              const h = state.hands[isLeft ? 1 : 0] || state.hands[0];
              let lx = isLeft ? -0.24 : 0.24, ly = -0.22, lz = -0.45;
              if (h) {
                lx = (h.x - 0.5) * 0.9;
                ly = (0.5 - h.y) * 0.7 - 0.1;
                lz = -0.35 - (h.z || 0.4) * 0.35;
              }
              const wx = cam3[0]*lx + cam3[1]*ly + cam3[2]*lz;
              const wy = 1.6 + cam3[3]*lx + cam3[4]*ly + cam3[5]*lz;
              const wz = cam3[6]*lx + cam3[7]*ly + cam3[8]*lz;
              return { transform: makeRigidTransform({ x: wx, y: wy, z: wz }, headOri) };
            }
          };
          cb(t, frame);
        });
      }
      cancelAnimationFrame(id) { window.cancelAnimationFrame(id); }
    }

    navigator.xr = {
      isSessionSupported: (mode) => Promise.resolve(mode === 'immersive-vr' || mode === 'inline'),
      requestSession: () => Promise.resolve(new SpatialXRSession())
    };
  }

  // ==================== 2. WEBGL АДАПТЕР ДЛЯ FLAT UNITY WEBGL (GTAGWEB И ДР.) ====================
  function findGameCanvas() {
    const list = Array.from(document.querySelectorAll('canvas'));
    return list.find(c => c.id !== 'svr_sbs_overlay' && c.width > 100) || list[0] || null;
  }

  let sbsCanvas = null, sbsCtx = null;
  function toggleSbsMirror(on) {
    state.sbsMirrorOn = on;
    if (on) {
      if (!sbsCanvas) {
        sbsCanvas = document.createElement('canvas');
        sbsCanvas.id = 'svr_sbs_overlay';
        sbsCanvas.style.cssText = 'position:fixed;inset:0;width:100vw;height:100vh;z-index:99990;pointer-events:none;background:#000;';
        document.body.appendChild(sbsCanvas);
        sbsCtx = sbsCanvas.getContext('2d');
      }
      sbsCanvas.style.display = 'block';
    } else if (sbsCanvas) {
      sbsCanvas.style.display = 'none';
    }
  }

  function sbsLoop() {
    if (state.sbsMirrorOn && sbsCanvas && sbsCtx) {
      const src = findGameCanvas();
      if (src) {
        if (sbsCanvas.width !== window.innerWidth || sbsCanvas.height !== window.innerHeight) {
          sbsCanvas.width = window.innerWidth;
          sbsCanvas.height = window.innerHeight;
        }
        const hw = sbsCanvas.width / 2, h = sbsCanvas.height;
        sbsCtx.fillStyle = '#000';
        sbsCtx.fillRect(0, 0, sbsCanvas.width, h);
        try {
          sbsCtx.drawImage(src, 0, 0, src.width, src.height, 0, 0, hw - 2, h);
          sbsCtx.drawImage(src, 0, 0, src.width, src.height, hw + 2, 0, hw - 2, h);
        } catch (e) {}
      }
    }
    requestAnimationFrame(sbsLoop);
  }
  requestAnimationFrame(sbsLoop);

  // Эмуляция клавиш WASD от левого стика геймпада
  const heldKeys = new Set();
  function setVirtualKey(key, code, down) {
    if (down && !heldKeys.has(code)) {
      heldKeys.add(code);
      window.dispatchEvent(new KeyboardEvent('keydown', { key, code, bubbles: true }));
    } else if (!down && heldKeys.has(code)) {
      heldKeys.delete(code);
      window.dispatchEvent(new KeyboardEvent('keyup', { key, code, bubbles: true }));
    }
  }

  // ==================== 3. ПРИЁМ ДАННЫХ ОТ ANDROID ====================
  window.onSpatialGameHead = function (m) {
    state.headMat = m;
    if (state.needRecenter) { recenter(); state.needRecenter = false; }
    if (state.gyroMouseOn) {
      const cam3 = getCam3();
      const yaw = Math.atan2(-cam3[2], -cam3[8]);
      const pitch = Math.asin(Math.max(-1, Math.min(1, -cam3[5])));
      const dYaw = yaw - state.lastYaw;
      const dPitch = pitch - state.lastPitch;
      state.lastYaw = yaw;
      state.lastPitch = pitch;
      if (Math.abs(dYaw) < 0.8 && Math.abs(dPitch) < 0.8 && (Math.abs(dYaw) > 0.001 || Math.abs(dPitch) > 0.001)) {
        const c = findGameCanvas();
        if (c) {
          c.dispatchEvent(new MouseEvent('mousemove', {
            bubbles: true,
            movementX: Math.round(-dYaw * 420),
            movementY: Math.round(dPitch * 420)
          }));
        }
      }
    }
  };

  window.onSpatialGameHands = function (hands) {
    state.hands = Array.isArray(hands) ? hands : [];
  };

  window.onSpatialGameAxes = function (lx, ly, rx, ry) {
    state.axes = [lx, ly, rx, ry];
    setVirtualKey('w', 'KeyW', ly < -0.35);
    setVirtualKey('s', 'KeyS', ly >  0.35);
    setVirtualKey('a', 'KeyA', lx < -0.35);
    setVirtualKey('d', 'KeyD', lx >  0.35);
  };

  window.onSpatialGameButton = function (name, pressed) {
    state.buttons[name] = pressed;
    if (pressed && name === 'START') recenter();
    const c = findGameCanvas();
    if (c && (name === 'R1' || name === 'R2' || name === 'A')) {
      c.dispatchEvent(new MouseEvent(pressed ? 'mousedown' : 'mouseup', { bubbles: true, button: 0 }));
    }
    if (c && (name === 'L1' || name === 'L2')) {
      c.dispatchEvent(new MouseEvent(pressed ? 'mousedown' : 'mouseup', { bubbles: true, button: 2 }));
    }
  };

  // ==================== 4. ПЛАВАЮЩАЯ МИНИ-ПАНЕЛЬ УПРАВЛЕНИЯ ====================
  function mountBar() {
    if (document.getElementById('svr_bar')) return;
    const bar = document.createElement('div');
    bar.id = 'svr_bar';
    bar.style.cssText = 'position:fixed;top:8px;left:50%;transform:translateX(-50%);z-index:999999;display:flex;gap:6px;background:rgba(7,12,24,0.82);padding:5px 8px;border-radius:99px;border:1px solid rgba(45,212,191,0.5);backdrop-filter:blur(8px);';
    const mkBtn = (txt, fn) => {
      const b = document.createElement('button');
      b.textContent = txt;
      b.style.cssText = 'background:rgba(45,212,191,0.16);color:#f8fafc;border:1px solid rgba(45,212,191,0.45);border-radius:99px;padding:5px 10px;font:700 11px sans-serif;';
      b.onclick = () => fn(b);
      return b;
    };
    bar.appendChild(mkBtn('✕ Выход', () => window.SpatialGameBridge && window.SpatialGameBridge.closeGame()));
    bar.appendChild(mkBtn('VRBox SBS: ВЫКЛ', (b) => {
      toggleSbsMirror(!state.sbsMirrorOn);
      b.textContent = 'VRBox SBS: ' + (state.sbsMirrorOn ? 'ВКЛ' : 'ВЫКЛ');
    }));
    bar.appendChild(mkBtn('Гиро: ВКЛ', (b) => {
      state.gyroMouseOn = !state.gyroMouseOn;
      b.textContent = 'Гиро: ' + (state.gyroMouseOn ? 'ВКЛ' : 'ВЫКЛ');
    }));
    bar.appendChild(mkBtn('Центр', () => recenter()));
    document.body.appendChild(bar);
  }
  if (document.body) mountBar();
  else window.addEventListener('DOMContentLoaded', mountBar);
})();
