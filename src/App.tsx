/**
 * @license
 * SPDX-License-Identifier: Apache-2.0
 */

export default function App() {
  return (
    <main className="fixed inset-0 h-screen w-screen overflow-hidden bg-[#050507]">
      <iframe
        src="/cockpit.html"
        title="PriCar"
        allow="autoplay; geolocation; microphone"
        className="block h-full w-full border-0 bg-[#050507]"
      />
    </main>
  );
}
