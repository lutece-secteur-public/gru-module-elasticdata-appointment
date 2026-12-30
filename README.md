# gru-module-elasticdata-appointment
Module for statistics on appointments

## Mappings

The deletions of the slots and of the history only touch the documents of the site. They use the exact values `nameInstance.keyword` (slots) and `appointmentId.keyword` (history). The default mappings of the module declare these fields. A site that overrides `elasticdata-appointment.appointmentSlotDataSource.mappings` or `elasticdata-appointment.appointmentHistoryDataSource.mappings` must keep them: without them, the deletions find no document and give no error.

An index created with the default mappings of a previous version already has these fields, Elasticsearch adds them with the first document. For an index with other mappings, check it before the update: `GET <index>/_mapping/field/nameInstance.keyword` must not be empty.

## Update of the index after an outage

Each change of an appointment, of a slot or of a form is recorded in the queue of the indexing before the call to Elasticsearch, and removed from it once Elasticsearch has taken it. While Elasticsearch does not answer, the events only fill the queue: they do not wait for Elasticsearch. After a workflow action, the state and the history are indexed in the background, once the action is saved: the agent does not wait for Elasticsearch.

The daemon `appointmentIndexReplay` does the pending updates as soon as Elasticsearch answers again, and at each of its runs. A change made before this version, or lost for another reason, needs a full indexing. A document whose content Elasticsearch refuses (status 400) is not tried again: a WARN of plugin-elasticdata counts them, and gives their ids at the DEBUG level.

The pending updates are shown in the back office screen of plugin-elasticdata under the data source `elasticdata-appointment.pending`. Do not remove them there: the changes would be missing in the indexes.

| Property| Description| Default Value|
|-----------------|-----------------|-----------------|
|  `daemon.appointmentIndexReplay.interval` | Seconds between two runs of the daemon| 300|
|  `daemon.appointmentIndexReplay.onstartup` | Start the daemon with the site (1) or not (0)| 1|

On a site with several instances, the daemon may run on each of them: an update reads the current data of the appointment again, so doing it twice gives the same index.

When two instances update the same appointment at the same time, the older data may be written last. Each update of an appointment has a number, given by the table of the queue that the instances share: after its write, an instance checks that its number is still the last one, and otherwise does the update again with the current data. This check is done for the appointments and their history, and for the reindexings of the slots of a form, whole or between two dates. It is not done between two updates of the same slot on two instances.

A slot may be reserved while the slots of its form are indexed again, for instance after the activation of the form. The reservation does not start the reindexing of the form again: the slot is written at once, its update stays in the queue, and the daemon writes this slot again when the reindexing ends. Until then, the index may show the places left before the reservation.

* The update done again is usually started at once. When the daemons of two instances do the same update at the same time, one of them records it again for the next run: after a long outage, the queue may need several runs to be empty.
* An instance killed between a late write and this check leaves the older data in the index, until the next change of the appointment or the next full indexing.
* As long as the reindexing of a form fails, the updates of its slots stay in the queue, and their number grows with the reservations. Each run of the daemon writes these slots again.
* The full indexing of plugin-elasticdata does not use this queue: a slot reserved while it runs may keep its old number of places in the index, until its next change.
