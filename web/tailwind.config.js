/** @type {import('tailwindcss').Config} */
export default {
  content: ['./index.html', './src/**/*.{vue,js,ts,jsx,tsx}'],
  darkMode: 'class',
  theme: {
    extend: {
      colors: {
        primary: 'var(--ds-primary)',
        surface: 'var(--ds-surface)',
        canvas: 'var(--ds-canvas)',
        muted: 'var(--ds-text-muted)',
      },
      borderRadius: {
        card: '12px',
      },
    },
  },
  corePlugins: {
    preflight: false,
  },
  plugins: [],
};
