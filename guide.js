const player = document.querySelector("video");

document.querySelectorAll("[data-time]").forEach((chapter) => {
    chapter.addEventListener("click", (event) => {
        if (event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) {
            return;
        }

        event.preventDefault();
        player.currentTime = Number(chapter.dataset.time);
        player.scrollIntoView({ block: "center" });
        player.focus({ preventScroll: true });
        player.play().catch(() => {
            // 浏览器禁止自动播放时，保留所选章节，用户可以点击原生播放按钮。
        });
    });
});
