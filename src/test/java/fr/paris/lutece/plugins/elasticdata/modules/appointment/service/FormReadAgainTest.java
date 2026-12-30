/*
 * Copyright (c) 2002-2021, City of Paris
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions
 * are met:
 *
 *  1. Redistributions of source code must retain the above copyright notice
 *     and the following disclaimer.
 *
 *  2. Redistributions in binary form must reproduce the above copyright notice
 *     and the following disclaimer in the documentation and/or other materials
 *     provided with the distribution.
 *
 *  3. Neither the name of 'Mairie de Paris' nor 'Lutece' nor the names of its
 *     contributors may be used to endorse or promote products derived from
 *     this software without specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
 * ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDERS OR CONTRIBUTORS BE
 * LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
 * CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
 * SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
 * INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
 * CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
 * ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
 * POSSIBILITY OF SUCH DAMAGE.
 *
 * License 1.0
 */
package fr.paris.lutece.plugins.elasticdata.modules.appointment.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntPredicate;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fr.paris.lutece.plugins.appointment.web.dto.AppointmentFormDTO;
import fr.paris.lutece.plugins.elasticdata.business.DataSource;
import fr.paris.lutece.plugins.libraryelastic.util.ElasticClientException;

/**
 * A form changes while its slots are indexed : the index ends with the current title of the form
 */
public class FormReadAgainTest
{
    private static final int FORM = 7;
    private static final LocalDate DAY = LocalDate.of( 2026, 12, 30 );

    private final PendingIndexActionsTest.MemoryQueue _queue = new PendingIndexActionsTest.MemoryQueue( );
    /** The title of the form in the database, null when the form is removed */
    private String _strTitle = "old";
    /** The titles written in the index, and the deletions */
    private final List<String> _listWrites = new ArrayList<>( );
    private Runnable _duringWrite;
    private boolean _bRefusesDeletions;
    private boolean _bQueuedAtDeletion;

    private PendingIndexActions.Queue _previousQueue;
    private IndexingSlotService.FormSlotsIndex _previousIndex;
    private IntPredicate _previousExists;
    private Runnable _previousWakeUp;

    /** Writes the title of the form it is given */
    private class TitleIndex implements IndexingSlotService.FormSlotsIndex
    {
        @Override
        public AppointmentFormDTO readForm( int nIdForm )
        {
            return form( );
        }

        @Override
        public void reindex( DataSource dataSource, AppointmentFormDTO form, StringBuilder logs )
        {
            write( form );
        }

        @Override
        public void reindexRange( DataSource dataSource, AppointmentFormDTO form, LocalDate startingDate, LocalDate endingDate, StringBuilder logs )
        {
            write( form );
        }

        @Override
        public void deleteSlots( DataSource dataSource, int nIdForm ) throws ElasticClientException
        {
            _bQueuedAtDeletion = PendingIndexActions.isPending( PendingIndexActions.key( PendingIndexActions.FORM, FORM ) );
            if ( _bRefusesDeletions )
            {
                throw new ElasticClientException( "refused", null );
            }
            _listWrites.add( "delete" );
        }

        private void write( AppointmentFormDTO form )
        {
            Runnable duringWrite = _duringWrite;
            _duringWrite = null;
            if ( duringWrite != null )
            {
                duringWrite.run( );
            }
            _listWrites.add( form.getTitle( ) );
        }
    }

    @BeforeEach
    void replaceServices( )
    {
        _previousQueue = PendingIndexActions._queue;
        _previousIndex = IndexingSlotService._formSlotsIndex;
        _previousExists = IndexingSlotService._formExists;
        _previousWakeUp = AppointmentIndexLog._wakeUp;
        PendingIndexActions._queue = _queue;
        IndexingSlotService._formSlotsIndex = new TitleIndex( );
        IndexingSlotService._formExists = nIdForm -> _strTitle != null;
        AppointmentIndexLog._wakeUp = ( ) -> { };
    }

    @AfterEach
    void restoreServices( )
    {
        PendingIndexActions._queue = _previousQueue;
        IndexingSlotService._formSlotsIndex = _previousIndex;
        IndexingSlotService._formExists = _previousExists;
        AppointmentIndexLog._wakeUp = _previousWakeUp;
    }

    private AppointmentFormDTO form( )
    {
        if ( _strTitle == null )
        {
            return null;
        }
        AppointmentFormDTO form = new AppointmentFormDTO( );
        form.setIdForm( FORM );
        form.setTitle( _strTitle );
        return form;
    }

    private void changeForm( )
    {
        PendingIndexActions.recordAndIndex( ( ) -> IndexingSlotService.indexForm( null, form( ) ), PendingIndexActions.key( PendingIndexActions.FORM, FORM ) );
    }

    @Test
    void theSecondPassReadsTheFormAgain( )
    {
        _duringWrite = ( ) -> {
            _strTitle = "new";
            changeForm( );
        };
        changeForm( );
        assertEquals( List.of( "old", "new" ), _listWrites );
        assertTrue( _queue.list( ).isEmpty( ) );
    }

    @Test
    void aFormChangedBeforeTheStartOfItsIndexing( )
    {
        AppointmentFormDTO oldForm = form( );
        _strTitle = "new";
        PendingIndexActions.record( PendingIndexActions.key( PendingIndexActions.FORM, FORM ) );
        IndexingSlotService.indexForm( null, oldForm );
        assertEquals( List.of( "new" ), _listWrites );
        assertTrue( _queue.list( ).isEmpty( ) );
    }

    @Test
    void aFormChangedBeforeTheStartOfTheIndexingOfARange( )
    {
        AppointmentFormDTO oldForm = form( );
        _strTitle = "new";
        PendingIndexActions.record( PendingIndexActions.key( PendingIndexActions.RANGE, FORM, DAY, DAY ) );
        IndexingSlotService.indexFormByDateRange( null, oldForm, DAY, DAY );
        assertEquals( List.of( "new" ), _listWrites );
        assertTrue( _queue.list( ).isEmpty( ) );
    }

    @Test
    void aFormRemovedBeforeTheSecondPass( )
    {
        // the second request arrives, then the form is removed on another instance
        _duringWrite = ( ) -> {
            changeForm( );
            _strTitle = null;
        };
        changeForm( );
        assertEquals( List.of( "old", "delete" ), _listWrites );
        assertTrue( _queue.list( ).isEmpty( ) );
    }

    @Test
    void theActionCreatedForARemovedFormIsRemovedWithItsSlots( )
    {
        // the removal is already done, here or on another instance : the queue is empty when the indexing starts
        AppointmentFormDTO oldForm = form( );
        _strTitle = null;
        IndexingSlotService.indexForm( null, oldForm );
        assertTrue( _bQueuedAtDeletion, "the indexing has created an action" );
        assertEquals( List.of( "delete" ), _listWrites );
        assertTrue( _queue.list( ).isEmpty( ) );
    }

    @Test
    void theActionCreatedForARemovedFormIsRemovedByTheDaemonWhenTheDeletionFails( )
    {
        AppointmentFormDTO oldForm = form( );
        _strTitle = null;
        _bRefusesDeletions = true;
        IndexingSlotService.indexForm( null, oldForm );
        assertEquals( 1, _queue.list( ).size( ) );

        _bRefusesDeletions = false;
        new AppointmentIndexReplayService( ).replay( );
        assertEquals( List.of( "delete" ), _listWrites );
        assertTrue( _queue.list( ).isEmpty( ) );
    }

    @Test
    void aFormRemovedBeforeTheIndexingOfARange( )
    {
        AppointmentFormDTO oldForm = form( );
        _strTitle = null;
        IndexingSlotService.indexFormByDateRange( null, oldForm, DAY, DAY );
        assertEquals( List.of( "delete" ), _listWrites );
        // the action of the range is removed by the daemon
        new AppointmentIndexReplayService( ).replay( );
        assertTrue( _queue.list( ).isEmpty( ) );
    }
}
