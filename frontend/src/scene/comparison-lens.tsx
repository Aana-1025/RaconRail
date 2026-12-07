import { useEffect, useRef } from 'react';
import {
  DirectionalLight, HemisphereLight, Mesh, MeshPhysicalMaterial,
  OrthographicCamera, Scene, TorusGeometry, WebGLRenderer,
} from 'three';

interface LensProps {
  angle: number;
  playing: boolean;
}

const responseMs = 52;
const floatPeriodMs = 8000;

export default function ComparisonLens({ angle, playing }: LensProps) {
  const canvasRef = useRef<HTMLCanvasElement>(null);
  const update = useRef<(pose: LensProps) => void>(undefined);

  useEffect(() => {
    if (!canvasRef.current) return;
    const canvas = canvasRef.current;

    let renderer: WebGLRenderer;
    try {
      renderer = new WebGLRenderer({ canvas, alpha: true, antialias: true, powerPreference: 'low-power' });
    } catch {
      return;
    }

    const scene = new Scene();
    const camera = new OrthographicCamera(-2.15, 2.15, 2.15, -2.15, 0.1, 30);
    camera.position.z = 8;
    const geometry = new TorusGeometry(1.55, 0.43, 24, 80);
    const material = new MeshPhysicalMaterial({
      color: '#d9bff0', metalness: 0.08, roughness: 0.29, clearcoat: 0.48, clearcoatRoughness: 0.3,
    });
    const lens = new Mesh(geometry, material);
    scene.add(lens, new HemisphereLight('#fff7ff', '#a4a1b6', 1.6));
    const key = new DirectionalLight('#fff4ee', 3.15);
    key.position.set(-3, 5, 5);
    const rim = new DirectionalLight('#c8bbff', 1.45);
    rim.position.set(4, -2, -2);
    scene.add(key, rim);

    let pose = { angle: 0, playing: false };
    let hoverX = 0;
    let hoverY = 0;
    let frame: number | undefined;
    let lastTime: number | undefined;
    let elapsed = 0;
    let inView = !('IntersectionObserver' in window);
    let lost = false;
    let painted = false;
    let width = 0;
    let height = 0;
    let ratio = 0;

    function paint(now: number) {
      frame = undefined;
      if (!inView || document.hidden || lost) return;

      const delta = lastTime === undefined ? 16 : Math.min(now - lastTime, 32);
      if (pose.playing) elapsed += delta;
      lastTime = pose.playing ? now : undefined;
      const turn = pose.angle * Math.PI / 180;
      const targetX = 0.25 + Math.cos(turn) * 0.18 + hoverY;
      const targetY = -0.35 + Math.sin(turn) * 0.66 + hoverX;
      const blend = pose.playing && painted ? 1 - Math.exp(-delta / responseMs) : 1;
      lens.rotation.x += (targetX - lens.rotation.x) * blend;
      lens.rotation.y += (targetY - lens.rotation.y) * blend;
      lens.position.y = pose.playing ? Math.sin(elapsed * 2 * Math.PI / floatPeriodMs) * 0.035 : 0;
      try {
        renderer.render(scene, camera);
      } catch {
        lost = true;
        painted = false;
        delete canvas.dataset.painted;
        return;
      }
      if (!painted) {
        painted = true;
        canvas.dataset.painted = 'true';
      }
      if (pose.playing) requestPaint();
    }

    function requestPaint() {
      if (frame === undefined && inView && !document.hidden && !lost && width > 0 && height > 0) {
        frame = requestAnimationFrame(paint);
      }
    }

    function stop() {
      if (frame !== undefined) cancelAnimationFrame(frame);
      frame = undefined;
      lastTime = undefined;
    }

    function resize() {
      const nextWidth = canvas.clientWidth;
      const nextHeight = canvas.clientHeight;
      const nextRatio = Math.min(window.devicePixelRatio || 1, nextWidth < 300 ? 1 : 1.5);
      if (!nextWidth || !nextHeight || (width === nextWidth && height === nextHeight && ratio === nextRatio)) return;
      width = nextWidth;
      height = nextHeight;
      ratio = nextRatio;
      renderer.setPixelRatio(ratio);
      renderer.setSize(width, height, false);
      requestPaint();
    }

    function clearHover() {
      hoverX = 0;
      hoverY = 0;
      requestPaint();
    }

    function move(event: PointerEvent) {
      if (!pose.playing || event.pointerType === 'touch' || !width || !height) return;
      hoverX = (event.offsetX / width - 0.5) * 0.35;
      hoverY = (event.offsetY / height - 0.5) * -0.32;
      requestPaint();
    }

    function visibilityChanged() {
      if (!inView || document.hidden) {
        clearHover();
        stop();
      } else requestPaint();
    }

    function contextLost(event: Event) {
      event.preventDefault();
      lost = true;
      painted = false;
      stop();
      delete canvas.dataset.painted;
    }

    function contextRestored() {
      lost = false;
      requestPaint();
    }

    update.current = next => {
      pose = next;
      if (pose.playing) requestPaint();
      else clearHover();
    };
    const sizeObserver = new ResizeObserver(resize);
    sizeObserver.observe(canvas);
    const visibilityObserver = 'IntersectionObserver' in window ? new IntersectionObserver(([entry]) => {
      inView = entry.isIntersecting;
      visibilityChanged();
    }) : undefined;
    visibilityObserver?.observe(canvas);
    canvas.addEventListener('pointermove', move);
    canvas.addEventListener('pointerleave', clearHover);
    canvas.addEventListener('webglcontextlost', contextLost);
    canvas.addEventListener('webglcontextrestored', contextRestored);
    document.addEventListener('visibilitychange', visibilityChanged);
    resize();

    return () => {
      update.current = undefined;
      stop();
      sizeObserver.disconnect();
      visibilityObserver?.disconnect();
      canvas.removeEventListener('pointermove', move);
      canvas.removeEventListener('pointerleave', clearHover);
      canvas.removeEventListener('webglcontextlost', contextLost);
      canvas.removeEventListener('webglcontextrestored', contextRestored);
      document.removeEventListener('visibilitychange', visibilityChanged);
      delete canvas.dataset.painted;
      geometry.dispose();
      material.dispose();
      renderer.dispose();
      renderer.forceContextLoss();
    };
  }, []);

  useEffect(() => update.current?.({ angle, playing }), [angle, playing]);
  return <canvas ref={canvasRef} aria-hidden="true"/>;
}
