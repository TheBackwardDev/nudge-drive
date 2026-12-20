-- "Send to Google Photos": albums Nudge created in a Google account's Google Photos, and what was uploaded.
CREATE TABLE `photo_albums` (
    `id` CHAR(36) NOT NULL,
    `user_id` CHAR(36) NOT NULL,
    `connected_account_id` CHAR(36) NOT NULL,
    `name` VARCHAR(191) NOT NULL,
    `google_album_id` VARCHAR(191) NOT NULL,
    `product_url` TEXT NULL,
    `item_count` INTEGER NOT NULL DEFAULT 0,
    `total_bytes` BIGINT NOT NULL DEFAULT 0,
    `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at` DATETIME(3) NOT NULL,

    INDEX `photo_albums_user_id_created_at_idx`(`user_id`, `created_at`),
    INDEX `photo_albums_connected_account_id_idx`(`connected_account_id`),
    PRIMARY KEY (`id`)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE `photo_album_items` (
    `id` CHAR(36) NOT NULL,
    `album_id` CHAR(36) NOT NULL,
    `file_name` VARCHAR(255) NOT NULL,
    `size_bytes` BIGINT NOT NULL DEFAULT 0,
    `mime_type` VARCHAR(127) NULL,
    `taken_at` DATETIME(3) NULL,
    `device_key` VARCHAR(191) NULL,
    `google_media_item_id` VARCHAR(191) NOT NULL,
    `product_url` TEXT NULL,
    `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),

    INDEX `photo_album_items_album_id_created_at_idx`(`album_id`, `created_at`),
    PRIMARY KEY (`id`)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

ALTER TABLE `photo_albums` ADD CONSTRAINT `photo_albums_user_id_fkey` FOREIGN KEY (`user_id`) REFERENCES `users`(`id`) ON DELETE CASCADE ON UPDATE CASCADE;
ALTER TABLE `photo_albums` ADD CONSTRAINT `photo_albums_connected_account_id_fkey` FOREIGN KEY (`connected_account_id`) REFERENCES `connected_accounts`(`id`) ON DELETE CASCADE ON UPDATE CASCADE;
ALTER TABLE `photo_album_items` ADD CONSTRAINT `photo_album_items_album_id_fkey` FOREIGN KEY (`album_id`) REFERENCES `photo_albums`(`id`) ON DELETE CASCADE ON UPDATE CASCADE;
