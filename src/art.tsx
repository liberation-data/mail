import type { ReactNode } from 'react'
import type { Scene } from './data'

/*
 * Pictures for the made-up attachments, drawn rather than shipped: a prototype with no photos to license.
 * Each is a 4:3 scene. The vision model's caption, not the picture, is what search reads.
 */

const SCENES: Record<Scene, ReactNode> = {
  falls: (
    <>
      <rect width="160" height="120" fill="#1f3d2b" />
      <path d="M0 0h160v40C120 30 100 50 80 40S30 20 0 35z" fill="#2f5d3a" />
      <rect x="66" y="8" width="26" height="80" rx="4" fill="#d9f0f7" opacity=".9" />
      <rect x="72" y="8" width="6" height="80" fill="#fff" opacity=".7" />
      <ellipse cx="80" cy="96" rx="52" ry="14" fill="#5aa6c2" />
      <ellipse cx="80" cy="92" rx="22" ry="5" fill="#e8f7fb" opacity=".8" />
      <path d="M0 80c14-10 30-6 44 2v38H0zM160 76c-16-8-32-4-46 6v38h46z" fill="#3e7a45" />
      <path d="M8 70l10-20 4 18 8-14 2 18M132 68l8-18 4 16 8-12" stroke="#6fbf5f" strokeWidth="3" fill="none" />
    </>
  ),
  'forest-trail': (
    <>
      <rect width="160" height="120" fill="#cfe3c2" />
      <rect y="0" width="160" height="70" fill="#e8f0d8" />
      {[14, 34, 120, 142, 56, 100].map((x, i) => (
        <g key={x}>
          <rect x={x} y={10 + (i % 3) * 4} width={5 + (i % 2) * 2} height="90" fill="#8a6f55" />
          <circle cx={x + 3} cy={16 + (i % 3) * 6} r={16 - (i % 3) * 2} fill={i % 2 ? '#4f8a4a' : '#62a05a'} />
        </g>
      ))}
      <path d="M62 120C70 100 90 92 84 70s-6-20 0-30h6c-6 12 4 22 6 34s-4 30 12 46z" fill="#c9a77c" />
      <rect y="100" width="160" height="20" fill="#7aa35e" opacity=".5" />
    </>
  ),
  'ridge-sunrise': (
    <>
      <defs>
        <linearGradient id="sky-sun" x1="0" y1="0" x2="0" y2="1">
          <stop offset="0" stopColor="#ffb36b" />
          <stop offset="1" stopColor="#ffe3b0" />
        </linearGradient>
      </defs>
      <rect width="160" height="120" fill="url(#sky-sun)" />
      <circle cx="104" cy="58" r="16" fill="#fff4d6" />
      <path d="M0 74l26-14 22 10 30-22 28 18 22-12 32 16v50H0z" fill="#5b7a8c" opacity=".7" />
      <path d="M0 88l30-10 34 8 30-14 34 12 32-6v42H0z" fill="#3a5a48" />
      <path d="M0 104h160v16H0z" fill="#2a3e2f" />
      <rect x="18" y="86" width="60" height="3" fill="#2a2a2a" />
      <circle cx="34" cy="100" r="9" stroke="#222" strokeWidth="3" fill="none" />
      <circle cx="60" cy="100" r="9" stroke="#222" strokeWidth="3" fill="none" />
      <path d="M34 100l10-12h14l2 12M44 88l-2-6" stroke="#d94f2b" strokeWidth="3" fill="none" />
    </>
  ),
  beach: (
    <>
      <rect width="160" height="120" fill="#bfe6f5" />
      <rect y="52" width="160" height="26" fill="#3a9cc7" />
      <path d="M0 74c20-4 40 4 60 0s40-4 60 0 30 2 40 0v6H0z" fill="#e8f8ff" />
      <path d="M0 78h160v42H0z" fill="#f1dfb4" />
      <path d="M0 90c30-12 60-6 80 2s50 6 80-4v32H0z" fill="#e6cf98" />
      <rect y="108" width="160" height="12" fill="#a27a52" />
      {[0, 20, 40, 60, 80, 100, 120, 140].map(x => (
        <rect key={x} x={x + 2} y="108" width="16" height="12" fill="#b88d61" />
      ))}
      <circle cx="132" cy="22" r="10" fill="#fff6c9" />
    </>
  ),
  'dogs-park': (
    <>
      <rect width="160" height="120" fill="#d7eef7" />
      <circle cx="30" cy="40" r="26" fill="#5b9a4e" />
      <circle cx="130" cy="34" r="30" fill="#4c8a43" />
      <rect x="27" y="50" width="6" height="30" fill="#7a5c43" />
      <rect x="127" y="50" width="6" height="30" fill="#7a5c43" />
      <rect y="76" width="160" height="44" fill="#8cc46f" />
      <g fill="#b07a45">
        <ellipse cx="58" cy="94" rx="16" ry="7" />
        <circle cx="74" cy="88" r="6" />
        <rect x="46" y="96" width="3" height="10" />
        <rect x="64" y="96" width="3" height="10" />
      </g>
      <g fill="#2f2f2f">
        <ellipse cx="104" cy="98" rx="14" ry="6" />
        <circle cx="118" cy="92" r="5" />
        <rect x="94" y="100" width="3" height="9" />
        <rect x="110" y="100" width="3" height="9" />
      </g>
    </>
  ),
  skyline: (
    <>
      <rect width="160" height="120" fill="#2b2a4c" />
      <rect y="60" width="160" height="60" fill="#463f6e" opacity=".6" />
      {[
        [6, 50, 18],
        [28, 30, 22],
        [54, 44, 16],
        [74, 20, 20],
        [98, 40, 18],
        [120, 28, 24],
        [146, 52, 14],
      ].map(([x, y, w]) => (
        <g key={x}>
          <rect x={x} y={y} width={w} height={120 - y!} fill="#14132a" />
          {Array.from({ length: 6 }, (_, i) => (
            <rect key={i} x={x! + 3 + (i % 2) * 8} y={y! + 6 + Math.floor(i / 2) * 12} width="4" height="5" fill="#ffd66b" opacity={i % 3 ? 0.9 : 0.4} />
          ))}
        </g>
      ))}
      <rect y="108" width="160" height="12" fill="#0c0b1c" />
    </>
  ),
  receipt: (
    <>
      <rect width="160" height="120" fill="#c8b9a6" />
      <path d="M48 6h64v104l-6-4-6 4-6-4-6 4-6-4-6 4-6-4-6 4-6-4-6 4-4-3z" fill="#fbfaf6" />
      {[18, 28, 38, 48, 58, 68].map((y, i) => (
        <g key={y}>
          <rect x="56" y={y} width={i === 0 ? 40 : 30} height="3" fill="#555" opacity={i === 0 ? 0.9 : 0.5} />
          {i > 0 && <rect x="92" y={y} width="12" height="3" fill="#555" opacity=".5" />}
        </g>
      ))}
      <rect x="56" y="84" width="48" height="1" fill="#555" />
      <rect x="56" y="90" width="20" height="4" fill="#333" />
      <rect x="86" y="90" width="18" height="4" fill="#333" />
    </>
  ),
  whiteboard: (
    <>
      <rect width="160" height="120" fill="#9aa3ad" />
      <rect x="12" y="10" width="136" height="92" rx="3" fill="#fbfcfd" />
      <path d="M24 40h112" stroke="#2b6cb0" strokeWidth="2" />
      {[34, 78, 120].map(x => (
        <circle key={x} cx={x} cy="40" r="4" fill="#e53e3e" />
      ))}
      {[56, 66, 76, 86].map(y => (
        <rect key={y} x="24" y={y} width={y === 56 ? 50 : 36} height="3" fill="#2f855a" opacity=".8" />
      ))}
      {[56, 66, 76].map(y => (
        <rect key={y} x="96" y={y} width="34" height="3" fill="#553c9a" opacity=".7" />
      ))}
      <rect x="20" y="102" width="120" height="4" fill="#7b8794" />
    </>
  ),
  kitchen: (
    <>
      <rect width="160" height="120" fill="#f4efe6" />
      <rect x="96" y="12" width="50" height="40" fill="#bfe0c9" />
      <path d="M96 32h50M121 12v40" stroke="#fff" strokeWidth="3" />
      <circle cx="112" cy="28" r="10" fill="#6aa86a" opacity=".7" />
      <rect x="0" y="66" width="160" height="10" fill="#c49a6c" />
      <rect x="0" y="76" width="160" height="44" fill="#e9e2d6" />
      {[8, 48, 88, 128].map(x => (
        <rect key={x} x={x} y="82" width="30" height="32" rx="2" fill="#ddd3c3" />
      ))}
      <rect x="20" y="20" width="44" height="6" fill="#c49a6c" />
      <circle cx="30" cy="14" r="5" fill="#e07a5f" />
      <rect x="44" y="9" width="8" height="11" fill="#81b29a" />
    </>
  ),
  floorplan: (
    <>
      <rect width="160" height="120" fill="#f7f9fc" />
      <g stroke="#2d3748" strokeWidth="2.5" fill="none">
        <rect x="12" y="12" width="136" height="96" />
        <path d="M60 12v44M12 56h88M100 12v96M100 70h48M60 56v52M12 84h48" />
      </g>
      <g fill="#718096" fontSize="7" fontFamily="sans-serif">
        <text x="20" y="36">Bed 1</text>
        <text x="68" y="36">Bed 2</text>
        <text x="112" y="40">Living</text>
        <text x="18" y="74">Study</text>
        <text x="68" y="84">Bed 3</text>
        <text x="110" y="92">Garage</text>
        <text x="18" y="100">Bed 4</text>
      </g>
    </>
  ),
}

export function Picture({ scene, label, className }: { readonly scene: Scene; readonly label?: string; readonly className?: string }) {
  return (
    <svg viewBox="0 0 160 120" className={className} role={label ? 'img' : undefined} aria-label={label} aria-hidden={label ? undefined : true} preserveAspectRatio="xMidYMid slice">
      {SCENES[scene]}
    </svg>
  )
}
